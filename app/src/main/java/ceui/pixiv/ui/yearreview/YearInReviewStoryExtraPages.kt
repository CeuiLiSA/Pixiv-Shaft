package ceui.pixiv.ui.yearreview

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Space
import androidx.core.graphics.ColorUtils
import androidx.core.widget.TextViewCompat
import ceui.lisa.R
import ceui.pixiv.shaftapi.YearInReviewActivitySummary
import ceui.pixiv.shaftapi.YearInReviewItem
import ceui.pixiv.shaftapi.YearInReviewPreferences
import ceui.pixiv.shaftapi.YearInReviewTimeSlots
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import com.google.android.flexbox.FlexWrap
import com.google.android.flexbox.FlexboxLayout
import java.util.Date
import java.util.Locale

// ── 3. 时光节律（全年热力图 + 24 小时作息 + 星期/季度节奏） ─────────────────────

internal fun YearInReviewStoryAdapter.PageHolder.bindRhythm(
    page: YearInReviewPage.Rhythm,
    c: YearInReviewChapterColors,
) {
    addChapterHeader("RHYTHM", context.getString(R.string.year_review_rhythm_title), c)

    var activeTab = page.defaultTab
    val container = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    val chartReplays = mutableListOf<() -> Unit>()
    val chartFinishes = mutableListOf<() -> Unit>()

    fun renderActivity(activity: YearInReviewActivitySummary) {
        container.removeAllViews()
        chartReplays.clear()
        chartFinishes.clear()

        // 1) 全年日历热力图卡片
        val daily = activity.daily.orEmpty()
        if (daily.isNotEmpty()) {
            val heatCard = storyCard(c, elevated = true, radiusDp = 24, padH = 16, padV = 16)
            val topRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topRow.addView(
                context.label(context.getString(R.string.year_review_heatmap_title), 14f, 700, c.inkPrimary),
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
            )
            val peakDay = activity.busiestDay?.takeIf { it.date.isNotBlank() && it.count > 0 }
                ?: daily.maxByOrNull { it.count }
            val readoutTv = pillTag(
                peakDay?.let {
                    context.getString(
                        R.string.year_review_heatmap_day_readout,
                        shortIsoDate(it.date),
                        numbers.format(it.count),
                    )
                }.orEmpty(),
                c,
                highlight = true,
            ).apply {
                fontFeatureSettings = "tnum"
                visibility = if (peakDay != null) View.VISIBLE else View.GONE
            }
            topRow.addView(readoutTv, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            heatCard.addView(topRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

            val heatmap = YearInReviewHeatmapView(context).apply {
                bind(page.year, daily, c, initialSelectedDate = peakDay?.date)
                setOnDaySelectedListener { date, count ->
                    readoutTv.visibility = View.VISIBLE
                    readoutTv.text = context.getString(
                        R.string.year_review_heatmap_day_readout,
                        shortIsoDate(date),
                        numbers.format(count),
                    )
                }
            }
            heatCard.addView(
                heatmap,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) },
            )
            heatCard.addView(
                context.label(context.getString(R.string.year_review_heatmap_hint), 11.5f, 500, c.inkSecondary).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) },
            )
            container.addView(heatCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            chartReplays += { heatmap.playRevealAnimation() }
            chartFinishes += { heatmap.finishRevealImmediately() }
        }

        // 2) 24 小时作息图卡片
        val byHour = activity.byHour.orEmpty()
        if (byHour.size == 24 && byHour.any { it > 0 }) {
            val hourCard = storyCard(c, radiusDp = 24, padH = 16, padV = 16)
            val topRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topRow.addView(
                context.label(context.getString(R.string.year_review_hourly_title), 14f, 700, c.inkPrimary),
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
            )
            dominantSlotLabel(activity.timeSlots)?.let { slotLabel ->
                topRow.addView(pillTag(slotLabel, c, highlight = true), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            }
            hourCard.addView(topRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

            val peakHour = activity.busiestHour?.takeIf { it in 0..23 }
                ?: byHour.indices.maxByOrNull { byHour[it] } ?: 21
            val hourReadout = context.label(
                context.getString(R.string.year_review_hourly_readout, peakHour, numbers.format(byHour[peakHour])),
                13f,
                700,
                c.accent,
            ).apply {
                fontFeatureSettings = "tnum"
            }
            hourCard.addView(
                hourReadout,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) },
            )

            val hourlyChart = YearInReviewHourlyChartView(context).apply {
                bind(byHour, c, initialHour = peakHour)
                setOnHourSelectedListener { h, count ->
                    hourReadout.text = context.getString(R.string.year_review_hourly_readout, h, numbers.format(count))
                }
            }
            hourCard.addView(
                hourlyChart,
                LinearLayout.LayoutParams(MATCH_PARENT, context.dp(132)).apply { topMargin = context.dp(6) },
            )
            hourCard.addView(
                context.label(context.getString(R.string.year_review_hourly_hint), 11.5f, 500, c.inkSecondary).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) },
            )
            container.addView(
                hourCard,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    if (container.childCount > 0) topMargin = context.dp(12)
                },
            )
            chartReplays += { hourlyChart.playRevealAnimation() }
            chartFinishes += { hourlyChart.finishRevealImmediately() }
        }

        // 3) 星期分布 & 工作日/周末对比 & 四季节奏
        val byWeekday = activity.byWeekday.orEmpty()
        val quarters = activity.quarters.orEmpty()
        val hasWeekSplit = activity.weekdayTotal + activity.weekendTotal > 0
        if ((byWeekday.size == 7 && byWeekday.any { it > 0 }) || hasWeekSplit || quarters.any { it > 0 }) {
            val paceCard = storyCard(c, radiusDp = 22, padH = 16, padV = 16)
            if (hasWeekSplit) {
                paceCard.addView(
                    context.label(context.getString(R.string.year_review_weekday_vs_weekend), 13f, 700, c.inkPrimary),
                )
                val bar = addStackedLegendBlock(
                    parent = paceCard,
                    items = listOf(
                        BreakdownEntry(context.getString(R.string.year_review_weekday_label), activity.weekdayTotal, c.accentFill),
                        BreakdownEntry(context.getString(R.string.year_review_weekend_label), activity.weekendTotal, c.chartSecondary),
                    ),
                    c = c,
                    topMarginDp = 8,
                )
                bar?.let { v ->
                    chartReplays += { v.playRevealAnimation() }
                    chartFinishes += { v.finishRevealImmediately() }
                }
            }

            if (byWeekday.size == 7 && byWeekday.any { it > 0 }) {
                val dowLabels = listOf(
                    R.string.year_review_dow_mon,
                    R.string.year_review_dow_tue,
                    R.string.year_review_dow_wed,
                    R.string.year_review_dow_thu,
                    R.string.year_review_dow_fri,
                    R.string.year_review_dow_sat,
                    R.string.year_review_dow_sun,
                ).map { context.getString(it) }
                paceCard.addView(
                    context.label(context.getString(R.string.year_review_weekdays_title), 12.5f, 700, c.inkSecondary),
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                        if (paceCard.childCount > 0) topMargin = context.dp(14)
                    },
                )
                val dowChart = YearInReviewMiniBarsView(context).apply {
                    bind(
                        dowLabels.mapIndexed { idx, label ->
                            YearInReviewMiniBarsView.Entry(label, byWeekday[idx])
                        },
                        c,
                        showTopValues = true,
                    )
                }
                paceCard.addView(
                    dowChart,
                    LinearLayout.LayoutParams(MATCH_PARENT, context.dp(98)).apply { topMargin = context.dp(6) },
                )
                chartReplays += { dowChart.playRevealAnimation() }
                chartFinishes += { dowChart.finishRevealImmediately() }
            }

            if (quarters.size == 4 && quarters.any { it > 0 }) {
                paceCard.addView(
                    context.label(context.getString(R.string.year_review_quarters_title), 12.5f, 700, c.inkSecondary),
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                        if (paceCard.childCount > 0) topMargin = context.dp(14)
                    },
                )
                val qChart = YearInReviewMiniBarsView(context).apply {
                    bind(
                        listOf("Q1", "Q2", "Q3", "Q4").mapIndexed { idx, label ->
                            YearInReviewMiniBarsView.Entry(label, quarters[idx])
                        },
                        c,
                        showTopValues = true,
                    )
                }
                paceCard.addView(
                    qChart,
                    LinearLayout.LayoutParams(MATCH_PARENT, context.dp(94)).apply { topMargin = context.dp(6) },
                )
                chartReplays += { qChart.playRevealAnimation() }
                chartFinishes += { qChart.finishRevealImmediately() }
            }

            container.addView(
                paceCard,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    if (container.childCount > 0) topMargin = context.dp(12)
                },
            )
        }
    }

    if (page.hasBothTabs) {
        val toggle = buildSegmentedToggle(
            firstLabel = context.getString(R.string.year_review_rhythm_tab_browsing),
            secondLabel = context.getString(R.string.year_review_rhythm_tab_actions),
            firstSelected = activeTab == RhythmSourceTab.BROWSING,
            c = c,
        ) { isFirst ->
            val next = if (isFirst) RhythmSourceTab.BROWSING else RhythmSourceTab.ACTIONS
            if (next != activeTab) {
                activeTab = next
                val target = if (next == RhythmSourceTab.BROWSING) page.browsingActivity else page.actionActivity
                if (target != null) {
                    renderActivity(target)
                    chartReplays.forEach { it() }
                }
            }
        }
        column.addView(
            toggle,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(16) },
        )
        staggerTargets += toggle
    }

    val initial = if (activeTab == RhythmSourceTab.BROWSING) {
        page.browsingActivity ?: page.actionActivity
    } else {
        page.actionActivity ?: page.browsingActivity
    }
    if (initial != null) {
        renderActivity(initial)
    }

    column.addView(
        container,
        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(14) },
    )
    staggerTargets += container
    customAnimations += { chartReplays.forEach { it() } }
    finishCustomAnimations += { chartFinishes.forEach { it() } }
}

private fun YearInReviewStoryAdapter.PageHolder.dominantSlotLabel(slots: YearInReviewTimeSlots?): String? {
    if (slots == null) return null
    val list = listOf(
        R.string.year_review_slot_dawn to slots.dawn,
        R.string.year_review_slot_morning to slots.morning,
        R.string.year_review_slot_afternoon to slots.afternoon,
        R.string.year_review_slot_evening to slots.evening,
    )
    val best = list.maxByOrNull { it.second }?.takeIf { it.second > 0 } ?: return null
    return context.getString(best.first)
}

// ── 8. 审美光谱（体裁 / 构图 / 热度 / 年代 / 篇幅 / 工具 & 系列） ─────────────────

internal fun YearInReviewStoryAdapter.PageHolder.bindSpectrum(
    page: YearInReviewPage.Spectrum,
    c: YearInReviewChapterColors,
) {
    addChapterHeader("SPECTRUM", context.getString(R.string.year_review_spectrum_title), c)

    var activeTab = page.defaultTab
    val container = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    val chartReplays = mutableListOf<() -> Unit>()
    val chartFinishes = mutableListOf<() -> Unit>()
    val tabMediaStart = mediaUpdaters.size
    val tabImgStart = managedImageViews.size

    fun renderPrefs(prefs: YearInReviewPreferences) {
        while (managedImageViews.size > tabImgStart) {
            val iv = managedImageViews.removeAt(managedImageViews.lastIndex)
            runCatching { com.bumptech.glide.Glide.with(iv).clear(iv) }
            iv.tag = null
        }
        while (mediaUpdaters.size > tabMediaStart) {
            mediaUpdaters.removeAt(mediaUpdaters.lastIndex)
        }
        container.removeAllViews()
        chartReplays.clear()
        chartFinishes.clear()

        val palette4 = spectrumColors(c)

        // 1) 体裁 & 画幅 & 创作方式 & 分级（合并进一张呼吸感清晰的光谱主卡）
        val mainCard = storyCard(c, elevated = true, radiusDp = 24, padH = 18, padV = 18)
        var addedToMain = false

        prefs.workFormats?.let { f ->
            if (f.illust + f.manga + f.ugoira + f.novel > 0) {
                mainCard.addView(context.label(context.getString(R.string.year_review_spectrum_formats), 13f, 700, c.inkPrimary))
                addStackedLegendBlock(
                    parent = mainCard,
                    items = listOf(
                        BreakdownEntry(context.getString(R.string.year_review_format_illust), f.illust, palette4[0]),
                        BreakdownEntry(context.getString(R.string.year_review_format_manga), f.manga, palette4[1]),
                        BreakdownEntry(context.getString(R.string.year_review_format_ugoira), f.ugoira, palette4[2]),
                        BreakdownEntry(context.getString(R.string.year_review_format_novel), f.novel, palette4[3]),
                    ),
                    c = c,
                )?.let { v ->
                    chartReplays += { v.playRevealAnimation() }
                    chartFinishes += { v.finishRevealImmediately() }
                }
                addedToMain = true
            }
        }

        prefs.orientationSplit?.let { o ->
            if (o.portrait + o.landscape + o.square > 0) {
                val head = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                head.addView(
                    context.label(context.getString(R.string.year_review_spectrum_orientation), 13f, 700, c.inkPrimary),
                    LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
                )
                if (prefs.hdWorks > 0) {
                    head.addView(
                        pillTag(context.getString(R.string.year_review_hd_works_pill, numbers.format(prefs.hdWorks)), c, highlight = true),
                    )
                }
                mainCard.addView(
                    head,
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                        if (addedToMain) topMargin = context.dp(16)
                    },
                )
                addStackedLegendBlock(
                    parent = mainCard,
                    items = listOf(
                        BreakdownEntry(context.getString(R.string.year_review_orient_portrait), o.portrait, palette4[0]),
                        BreakdownEntry(context.getString(R.string.year_review_orient_landscape), o.landscape, palette4[1]),
                        BreakdownEntry(context.getString(R.string.year_review_orient_square), o.square, palette4[2]),
                    ),
                    c = c,
                )?.let { v ->
                    chartReplays += { v.playRevealAnimation() }
                    chartFinishes += { v.finishRevealImmediately() }
                }
                addedToMain = true
            }
        }

        prefs.aiSplit?.let { ai ->
            if (ai.handDrawn + ai.aiGenerated > 0) {
                mainCard.addView(
                    context.label(context.getString(R.string.year_review_spectrum_origin), 13f, 700, c.inkPrimary),
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                        if (addedToMain) topMargin = context.dp(16)
                    },
                )
                addStackedLegendBlock(
                    parent = mainCard,
                    items = listOf(
                        BreakdownEntry(context.getString(R.string.year_review_ai_hand_drawn), ai.handDrawn, palette4[0]),
                        BreakdownEntry(context.getString(R.string.year_review_ai_generated), ai.aiGenerated, palette4[2]),
                    ),
                    c = c,
                )?.let { v ->
                    chartReplays += { v.playRevealAnimation() }
                    chartFinishes += { v.finishRevealImmediately() }
                }
                addedToMain = true
            }
        }

        if (!page.hideR18) {
            prefs.ratingSplit?.let { r ->
                if (r.allAges + r.r18 + r.r18g > 0) {
                    mainCard.addView(
                        context.label(context.getString(R.string.year_review_spectrum_rating), 13f, 700, c.inkPrimary),
                        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                            if (addedToMain) topMargin = context.dp(16)
                        },
                    )
                    addStackedLegendBlock(
                        parent = mainCard,
                        items = listOf(
                            BreakdownEntry(context.getString(R.string.year_review_rating_all_ages), r.allAges, palette4[0]),
                            BreakdownEntry(context.getString(R.string.year_review_rating_r18), r.r18, palette4[1]),
                            BreakdownEntry(context.getString(R.string.year_review_rating_r18g), r.r18g, palette4[2]),
                        ),
                        c = c,
                    )?.let { v ->
                        chartReplays += { v.playRevealAnimation() }
                        chartFinishes += { v.finishRevealImmediately() }
                    }
                    addedToMain = true
                }
            }
        }

        if (addedToMain) {
            container.addView(mainCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        // 2) 热度偏好 & 代表作品
        prefs.popularity?.takeIf { it.sampled > 0 }?.let { pop ->
            val popCard = storyCard(c, radiusDp = 22, padH = 18, padV = 16)
            popCard.addView(context.label(context.getString(R.string.year_review_spectrum_popularity), 13.5f, 700, c.inkPrimary))
            if (pop.medianBookmarks > 0 || pop.avgBookmarks > 0) {
                popCard.addView(
                    context.label(
                        context.getString(
                            R.string.year_review_pop_median_avg,
                            numbers.format(pop.medianBookmarks),
                            numbers.format(pop.avgBookmarks),
                        ),
                        12.5f,
                        600,
                        c.accent,
                    ).apply { fontFeatureSettings = "tnum" },
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) },
                )
            }
            pop.buckets?.let { b ->
                addStackedLegendBlock(
                    parent = popCard,
                    items = listOf(
                        BreakdownEntry(context.getString(R.string.year_review_pop_under_100), b.under100, palette4[3]),
                        BreakdownEntry(context.getString(R.string.year_review_pop_100_999), b.b100to999, palette4[2]),
                        BreakdownEntry(context.getString(R.string.year_review_pop_1k_9k), b.b1kTo9k, palette4[1]),
                        BreakdownEntry(context.getString(R.string.year_review_pop_over_10k), b.over10k, palette4[0]),
                    ),
                    c = c,
                )?.let { v ->
                    chartReplays += { v.playRevealAnimation() }
                    chartFinishes += { v.finishRevealImmediately() }
                }
            }
            container.addView(
                popCard,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    if (container.childCount > 0) topMargin = context.dp(12)
                },
            )
            pop.mostPopularWork?.takeIf { it.isValidItem() }?.let { work ->
                val sub = work.totalBookmarks?.takeIf { it > 0 }?.let {
                    "${context.getString(R.string.year_review_most_popular_work)} · ${numbers.format(it)}"
                } ?: context.getString(R.string.year_review_most_popular_work)
                container.addView(
                    compactWorkRow(work, sub, c),
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) },
                )
            }
            pop.mostNicheWork?.takeIf { it.isValidItem() && !it.sameTargetAs(pop.mostPopularWork) }?.let { work ->
                val sub = work.totalBookmarks?.takeIf { it >= 0 }?.let {
                    "${context.getString(R.string.year_review_most_niche_work)} · ${numbers.format(it)}"
                } ?: context.getString(R.string.year_review_most_niche_work)
                container.addView(
                    compactWorkRow(work, sub, c),
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) },
                )
            }
        }

        // 3) 年代跨度 & 篇幅统计
        val era = prefs.era
        val pages = prefs.pages
        val novels = prefs.novels
        val hasEra = era != null && (era.oldestYear != null || era.currentYearWorks > 0 || era.classicWorks > 0)
        val hasLen = (pages != null && pages.totalPages > 0) || (novels != null && novels.count > 0)
        if (hasEra || hasLen) {
            val detailCard = storyCard(c, radiusDp = 22, padH = 18, padV = 16)
            if (hasEra) {
                detailCard.addView(context.label(context.getString(R.string.year_review_spectrum_era), 13.5f, 700, c.inkPrimary))
                val eraPills = FlexboxLayout(context).apply { flexWrap = FlexWrap.WRAP }
                if (era.oldestYear != null && era.newestYear != null) {
                    eraPills.addView(
                        pillTag(context.getString(R.string.year_review_era_span, era.oldestYear, era.newestYear), c, highlight = true),
                        FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                            marginEnd = context.dp(8)
                            topMargin = context.dp(8)
                        },
                    )
                }
                if (era.currentYearWorks > 0) {
                    eraPills.addView(
                        pillTag(context.getString(R.string.year_review_era_current_year, numbers.format(era.currentYearWorks)), c),
                        FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                            marginEnd = context.dp(8)
                            topMargin = context.dp(8)
                        },
                    )
                }
                if (era.classicWorks > 0) {
                    eraPills.addView(
                        pillTag(context.getString(R.string.year_review_era_classic, numbers.format(era.classicWorks)), c),
                        FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = context.dp(8) },
                    )
                }
                detailCard.addView(eraPills, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }

            if (hasLen) {
                detailCard.addView(
                    context.label(context.getString(R.string.year_review_spectrum_length), 13.5f, 700, c.inkPrimary),
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                        if (hasEra) topMargin = context.dp(14)
                    },
                )
                if (pages != null && pages.totalPages > 0) {
                    detailCard.addView(
                        context.label(
                            context.getString(
                                R.string.year_review_pages_summary,
                                numbers.format(pages.singlePage),
                                numbers.format(pages.multiPage),
                                numbers.format(pages.totalPages),
                            ),
                            13f,
                            500,
                            c.inkSecondary,
                        ).apply {
                            fontFeatureSettings = "tnum"
                            lineHeightRatio(1.4f)
                        },
                        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) },
                    )
                }
                if (novels != null && novels.count > 0) {
                    detailCard.addView(
                        context.label(
                            context.getString(
                                R.string.year_review_novel_chars_summary,
                                numbers.format(novels.count),
                                numbers.format(novels.totalChars),
                            ),
                            13f,
                            500,
                            c.inkSecondary,
                        ).apply {
                            fontFeatureSettings = "tnum"
                            lineHeightRatio(1.4f)
                        },
                        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) },
                    )
                }
            }

            container.addView(
                detailCard,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    if (container.childCount > 0) topMargin = context.dp(12)
                },
            )

            era?.oldestWork?.takeIf { it.isValidItem() }?.let { work ->
                val yrSuffix = work.createDate?.take(4)?.takeIf { it.length == 4 }?.let { " · $it" }.orEmpty()
                container.addView(
                    compactWorkRow(work, context.getString(R.string.year_review_oldest_work) + yrSuffix, c),
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) },
                )
            }
            pages?.longestWork?.takeIf { it.isValidItem() && (pages.maxPages > 1) }?.let { work ->
                container.addView(
                    compactWorkRow(work, context.getString(R.string.year_review_longest_manga, numbers.format(pages.maxPages)), c),
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) },
                )
            }
            novels?.longestNovel?.takeIf { it.isValidItem() && novels.maxChars > 0 }?.let { work ->
                container.addView(
                    compactWorkRow(work, context.getString(R.string.year_review_longest_novel, numbers.format(novels.maxChars)), c),
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) },
                )
            }
        }

        // 4) 创作工具 & 追更系列
        val tools = prefs.topTools.orEmpty().filter { it.name.isNotBlank() && it.works > 0 }.take(6)
        val series = prefs.topSeries.orEmpty().filter { it.id > 0L && !it.title.isNullOrBlank() }.take(4)
        if (tools.isNotEmpty() || series.isNotEmpty()) {
            val extraCard = storyCard(c, radiusDp = 22, padH = 18, padV = 16)
            if (tools.isNotEmpty()) {
                extraCard.addView(context.label(context.getString(R.string.year_review_top_tools), 12.5f, 700, c.inkSecondary))
                val flex = FlexboxLayout(context).apply { flexWrap = FlexWrap.WRAP }
                tools.forEachIndexed { idx, tool ->
                    flex.addView(
                        pillTag("${tool.name} · ${numbers.format(tool.works)}", c, highlight = idx == 0),
                        FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                            marginEnd = context.dp(8)
                            topMargin = context.dp(8)
                        },
                    )
                }
                extraCard.addView(flex, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }
            if (series.isNotEmpty()) {
                extraCard.addView(
                    context.label(context.getString(R.string.year_review_top_series), 12.5f, 700, c.inkSecondary),
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                        if (tools.isNotEmpty()) topMargin = context.dp(14)
                    },
                )
                series.forEach { s ->
                    val row = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        minimumHeight = context.dp(46)
                        setPadding(context.dp(4), context.dp(8), context.dp(4), context.dp(8))
                        background = context.ripple(null, shape(context.dpF(12f), Color.WHITE))
                        isClickable = true
                        isFocusable = true
                        setOnClickListener { callbacks.onSeriesClick(s.id, s.type) }
                        pressScale()
                    }
                    row.addView(
                        context.label(s.title.orEmpty(), 14.5f, 600, c.inkPrimary).apply {
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        },
                        LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
                    )
                    if (s.works > 0) {
                        row.addView(
                            context.label(
                                context.getString(R.string.year_review_works_count_short, numbers.format(s.works)),
                                12f,
                                600,
                                c.accent,
                            ).apply { fontFeatureSettings = "tnum" },
                            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                                marginStart = context.dp(8)
                                marginEnd = context.dp(4)
                            },
                        )
                    }
                    row.addView(chevronView(c.inkSecondary), LinearLayout.LayoutParams(context.dp(18), context.dp(18)))
                    extraCard.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                }
            }
            container.addView(
                extraCard,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    if (container.childCount > 0) topMargin = context.dp(12)
                },
            )
        }

        for (i in tabMediaStart until mediaUpdaters.size) {
            mediaUpdaters[i](media, profile)
        }
    }

    if (page.hasBothTabs) {
        val toggle = buildSegmentedToggle(
            firstLabel = context.getString(R.string.year_review_tab_bookmarks),
            secondLabel = context.getString(R.string.year_review_tab_browsing),
            firstSelected = activeTab == TasteSourceTab.ACTIONS,
            c = c,
        ) { isFirst ->
            val next = if (isFirst) TasteSourceTab.ACTIONS else TasteSourceTab.BROWSING
            if (next != activeTab) {
                activeTab = next
                val target = if (next == TasteSourceTab.ACTIONS) page.actionPrefs else page.browsingPrefs
                if (target != null) {
                    renderPrefs(target)
                    chartReplays.forEach { it() }
                }
            }
        }
        column.addView(
            toggle,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(16) },
        )
        staggerTargets += toggle
    }

    val initial = if (activeTab == TasteSourceTab.ACTIONS) {
        page.actionPrefs ?: page.browsingPrefs
    } else {
        page.browsingPrefs ?: page.actionPrefs
    }
    if (initial != null) {
        renderPrefs(initial)
    }

    column.addView(
        container,
        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(14) },
    )
    staggerTargets += container
    customAnimations += { chartReplays.forEach { it() } }
    finishCustomAnimations += { chartFinishes.forEach { it() } }
}

// ── 10. 全站共鸣（慧眼早发现 / 全站最共鸣 / 小众宝藏） ─────────────────────────

internal fun YearInReviewStoryAdapter.PageHolder.bindCommunity(
    page: YearInReviewPage.Community,
    c: YearInReviewChapterColors,
) {
    addChapterHeader("COMMUNITY", context.getString(R.string.year_review_community_title), c)

    val community = page.community
    val subtitleTv = context.label(context.getString(R.string.year_review_community_subtitle), 13.5f, 500, c.inkSecondary).apply {
        lineHeightRatio(1.45f)
    }
    column.addView(
        subtitleTv,
        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) },
    )
    staggerTargets += subtitleTv

    if (community.matchedWorks > 0) {
        val summaryPill = pillTag(
            context.getString(
                R.string.year_review_community_matched,
                numbers.format(community.matchedWorks),
                numbers.format(community.totalCommunityBookmarks),
            ),
            c,
            highlight = true,
        )
        column.addView(
            summaryPill,
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = context.dp(12) },
        )
        staggerTargets += summaryPill
    }

    val early = community.earlyDiscoveryWork?.takeIf { it.isValidItem() }
    val resonant = community.mostResonantWork?.takeIf { it.isValidItem() }
    val rare = community.rareGemWork?.takeIf { it.isValidItem() }

    // 选一个主视觉全宽焦点大卡（优先慧眼早发现，其次全站最共鸣）
    val leadItem = early ?: resonant ?: rare
    if (leadItem != null) {
        val isEarlyLead = leadItem === early
        val isResonantLead = !isEarlyLead && leadItem === resonant
        val badgeText = when {
            isEarlyLead && (leadItem.earlierThanPct ?: 0) > 0 ->
                "✦ ${context.getString(R.string.year_review_early_discovery_badge, leadItem.earlierThanPct ?: 0)}"
            isEarlyLead ->
                "✦ ${context.getString(R.string.year_review_early_discovery_tag)}"
            isResonantLead ->
                "✦ ${context.getString(R.string.year_review_most_resonant_badge, numbers.format(leadItem.communityBookmarks ?: 0))}"
            else ->
                "✦ ${context.getString(R.string.year_review_rare_gem_badge, numbers.format(leadItem.communityBookmarks ?: 0))}"
        }
        val metaLine = when {
            isEarlyLead -> {
                val dateStr = leadItem.userAt?.let { dateFormat.format(Date(it)) } ?: ""
                if (dateStr.isNotBlank() && (leadItem.communityBookmarks ?: 0) > 0) {
                    context.getString(
                        R.string.year_review_early_discovery_meta,
                        numbers.format(leadItem.communityBookmarks ?: 0),
                        dateStr,
                    )
                } else {
                    context.getString(R.string.year_review_early_discovery_tag)
                }
            }
            isResonantLead -> context.getString(R.string.year_review_most_resonant_tag)
            else -> context.getString(R.string.year_review_rare_gem_tag)
        }
        val heroCard = buildSpotlightWorkCard(leadItem, badgeText, metaLine, c)
        column.addView(
            heroCard,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(16) },
        )
        staggerTargets += heroCard
    }

    if (resonant != null && resonant !== leadItem && !resonant.sameTargetAs(leadItem)) {
        val label = "${context.getString(R.string.year_review_most_resonant_tag)} · " +
            context.getString(R.string.year_review_most_resonant_badge, numbers.format(resonant.communityBookmarks ?: 0))
        val row = compactWorkRow(resonant, label, c)
        column.addView(
            row,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) },
        )
        staggerTargets += row
    }

    if (rare != null && rare !== leadItem && !rare.sameTargetAs(leadItem) && !rare.sameTargetAs(resonant)) {
        val label = "${context.getString(R.string.year_review_rare_gem_tag)} · " +
            context.getString(R.string.year_review_rare_gem_badge, numbers.format(rare.communityBookmarks ?: 0))
        val row = compactWorkRow(rare, label, c)
        column.addView(
            row,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) },
        )
        staggerTargets += row
    }
}

private fun YearInReviewStoryAdapter.PageHolder.buildSpotlightWorkCard(
    item: YearInReviewItem,
    badgeText: String,
    metaLine: String,
    c: YearInReviewChapterColors,
): LinearLayout {
    val card = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = context.ripple(
            shape(context.dpF(24f), c.cardElevatedFill, c.cardStroke, context.hairlinePx()),
            shape(context.dpF(24f), Color.WHITE),
        )
        clipToOutline = true
        isClickable = true
        isFocusable = true
        setOnClickListener { callbacks.onItemClick(item) }
        pressScale()
    }

    val coverFrame = FrameLayout(context).apply {
        background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(c.chipFill, c.cardFill))
    }
    val placeholder = ImageView(context).apply {
        setImageResource(workIconFor(item.type))
        imageTintList = ColorStateList.valueOf(c.accent)
        alpha = 0.55f
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    coverFrame.addView(placeholder, FrameLayout.LayoutParams(context.dp(44), context.dp(44), Gravity.CENTER))

    val coverImg = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        visibility = View.GONE
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    coverFrame.addView(coverImg, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

    val badge = context.label(badgeText, 12f, 700, Color.WHITE).apply {
        background = shape(999f, 0xB812121D.toInt(), 0x44FFFFFF, context.hairlinePx())
        setPadding(context.dp(12), context.dp(6), context.dp(12), context.dp(6))
        fontFeatureSettings = "tnum"
    }
    coverFrame.addView(
        badge,
        FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
            marginStart = context.dp(14)
            topMargin = context.dp(14)
            marginEnd = context.dp(14)
        },
    )
    card.addView(coverFrame, LinearLayout.LayoutParams(MATCH_PARENT, context.dp(192)))

    val footer = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(18), context.dp(14), context.dp(14), context.dp(16))
    }
    val textCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    val titleTv = context.label(itemDisplayName(item), 17f, 700, c.inkPrimary).apply {
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        lineHeightRatio(1.3f)
    }
    textCol.addView(titleTv)
    textCol.addView(
        context.label(metaLine, 12.5f, 500, c.inkSecondary).apply {
            fontFeatureSettings = "tnum"
            lineHeightRatio(1.35f)
        },
        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) },
    )
    mediaUpdaters += { map, _ ->
        bindCoverImage(coverImg, map.coverFor(item.type, item.id))
        if (item.title.isNullOrBlank() && item.name.isNullOrBlank()) {
            map.titleFor(item.type, item.id)?.let { titleTv.text = it }
        }
    }
    footer.addView(textCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    footer.addView(chevronView(c.accent), LinearLayout.LayoutParams(context.dp(22), context.dp(22)))
    card.addView(footer, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    return card
}

// ── 11. PixShaft 云端生态（云端搜图 / 陪伴天数 / 翻译 / 画单 / 会员与版本） ────────

internal fun YearInReviewStoryAdapter.PageHolder.bindPlatform(
    page: YearInReviewPage.Platform,
    c: YearInReviewChapterColors,
) {
    addChapterHeader("PIXSHAFT CLOUD", context.getString(R.string.year_review_platform_title), c)

    // 1) 云端搜图大卡
    page.search?.let { s ->
        val searchCard = storyCard(c, elevated = true, radiusDp = 24)
        searchCard.addView(context.label(context.getString(R.string.year_review_platform_search_title), 13.5f, 700, c.inkSecondary))

        val bigFlows = context.label(numbers.format(s.totalFlows), 46f, 800, c.accent).apply {
            fontFeatureSettings = "tnum"
            letterSpacing = -0.03f
        }
        countUpTargets += bigFlows to s.totalFlows
        searchCard.addView(
            bigFlows,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) },
        )

        val metricsRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val flowsCell = metricInlineCell(context.getString(R.string.year_review_search_flows), c)
        flowsCell.second.text = numbers.format(s.totalFlows)
        val cachePct = if (s.totalRequests > 0) (s.cacheHits * 100 / s.totalRequests) else 0
        val cacheCell = metricInlineCell(context.getString(R.string.year_review_search_cache_rate), c)
        cacheCell.second.text = "$cachePct%"
        val latencyCell = metricInlineCell(context.getString(R.string.year_review_search_avg_ms), c)
        latencyCell.second.text = s.avgDurationMs?.let { "${it}ms" } ?: "—"
        metricsRow.addView(flowsCell.first, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        metricsRow.addView(cacheCell.first, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        metricsRow.addView(latencyCell.first, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        searchCard.addView(
            metricsRow,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) },
        )

        if (s.maxFlowPages > 0 || s.totalRequests > 0) {
            searchCard.addView(
                pillTag(
                    context.getString(
                        R.string.year_review_search_depth_pill,
                        numbers.format(s.maxFlowPages.coerceAtLeast(1)),
                        numbers.format(s.totalRequests),
                    ),
                    c,
                    highlight = true,
                ),
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = context.dp(12) },
            )
        }

        val topQueries = s.topQueries.orEmpty().filter { it.query.isNotBlank() }.take(8)
        if (topQueries.isNotEmpty()) {
            searchCard.addView(
                context.label(context.getString(R.string.year_review_search_top_queries), 12f, 700, c.inkSecondary),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(14) },
            )
            val flex = FlexboxLayout(context).apply { flexWrap = FlexWrap.WRAP }
            topQueries.forEachIndexed { idx, q ->
                val chip = pillTag("${q.query} · ${numbers.format(q.count)}", c, highlight = idx == 0).apply {
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { callbacks.onTagClick(q.query) }
                    pressScale()
                }
                flex.addView(
                    chip,
                    FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                        marginEnd = context.dp(6)
                        topMargin = context.dp(6)
                    },
                )
            }
            searchCard.addView(flex, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        column.addView(
            searchCard,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(16) },
        )
        staggerTargets += searchCard
    }

    // 2) 全年陪伴天数（带 12 月柱图）
    page.presence?.let { p ->
        val presCard = storyCard(c, radiusDp = 22, padH = 18, padV = 16)
        presCard.addView(context.label(context.getString(R.string.year_review_platform_presence_title), 13.5f, 700, c.inkPrimary))
        presCard.addView(
            context.label(
                context.getString(
                    R.string.year_review_presence_days_summary,
                    numbers.format(p.activeDays),
                    numbers.format(p.bookmarkedDays),
                    numbers.format(p.longestStreak),
                ),
                13f,
                600,
                c.accent,
            ).apply {
                fontFeatureSettings = "tnum"
                lineHeightRatio(1.4f)
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) },
        )
        val byMonth = p.byMonth.orEmpty()
        if (byMonth.size == 12 && byMonth.any { it > 0 }) {
            val chart = YearInReviewMiniBarsView(context).apply {
                bind(
                    byMonth.mapIndexed { idx, v -> YearInReviewMiniBarsView.Entry((idx + 1).toString(), v) },
                    c,
                    showTopValues = false,
                )
            }
            presCard.addView(
                chart,
                LinearLayout.LayoutParams(MATCH_PARENT, context.dp(86)).apply { topMargin = context.dp(10) },
            )
            customAnimations += { chart.playRevealAnimation() }
            finishCustomAnimations += { chart.finishRevealImmediately() }
        }
        column.addView(
            presCard,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) },
        )
        staggerTargets += presCard
    }

    // 3) 翻译 & 画单
    page.translate?.let { tr ->
        val trCard = storyCard(c, radiusDp = 22, padH = 18, padV = 16)
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(
            context.label(context.getString(R.string.year_review_platform_translate_title), 13.5f, 700, c.inkPrimary),
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
        )
        tr.topModel?.takeIf(String::isNotBlank)?.let { modelName ->
            row.addView(pillTag(modelName, c, highlight = true))
        }
        trCard.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        trCard.addView(
            context.label(
                context.getString(
                    R.string.year_review_translate_summary,
                    numbers.format(tr.requests),
                    numbers.format(tr.totalChars),
                ),
                14f,
                600,
                c.inkSecondary,
            ).apply { fontFeatureSettings = "tnum" },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) },
        )
        column.addView(
            trCard,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) },
        )
        staggerTargets += trCard
    }

    page.artlists?.let { al ->
        val alCard = storyCard(c, radiusDp = 22, padH = 18, padV = 16)
        alCard.addView(context.label(context.getString(R.string.year_review_platform_artlists_title), 13.5f, 700, c.inkPrimary))
        val summaryParts = buildList {
            if (al.createdCount > 0 || al.curatedWorks > 0 || al.savesReceived > 0) {
                add(
                    context.getString(
                        R.string.year_review_artlists_summary,
                        numbers.format(al.createdCount),
                        numbers.format(al.curatedWorks),
                        numbers.format(al.savesReceived),
                    ),
                )
            }
            if (al.savedOthersCount > 0) {
                add(
                    context.getString(
                        R.string.year_review_artlists_saved_others,
                        numbers.format(al.savedOthersCount),
                    ),
                )
            }
        }
        if (summaryParts.isNotEmpty()) {
            alCard.addView(
                context.label(summaryParts.joinToString(" · "), 13.5f, 600, c.inkSecondary).apply {
                    fontFeatureSettings = "tnum"
                    lineHeightRatio(1.4f)
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) },
            )
        }
        al.topArtlist?.takeIf { it.id > 0L && it.name.isNotBlank() }?.let { top ->
            val topRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = context.dp(48)
                setPadding(context.dp(12), context.dp(8), context.dp(10), context.dp(8))
                background = context.ripple(
                    shape(context.dpF(14f), c.chipFill, c.chipStroke, context.hairlinePx()),
                    shape(context.dpF(14f), Color.WHITE),
                )
                isClickable = true
                isFocusable = true
                setOnClickListener { callbacks.onArtlistClick(top.id) }
                pressScale()
            }
            val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            col.addView(
                context.label(top.name, 14.5f, 700, c.inkPrimary).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
            )
            col.addView(
                context.label(
                    context.getString(
                        R.string.year_review_artlists_top,
                        numbers.format(top.workCount),
                        numbers.format(top.saveCount),
                    ),
                    11.5f,
                    600,
                    c.accent,
                ).apply { fontFeatureSettings = "tnum" },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(2) },
            )
            topRow.addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            topRow.addView(chevronView(c.accent), LinearLayout.LayoutParams(context.dp(18), context.dp(18)))
            alCard.addView(
                topRow,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) },
            )
        }
        column.addView(
            alCard,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) },
        )
        staggerTargets += alCard
    }

    // 4) 同行印记与用过的版本
    val m = page.membership
    val versions = page.appVersions
    if (m != null || versions.isNotEmpty()) {
        val compCard = storyCard(c, radiusDp = 22, padH = 18, padV = 16)
        compCard.addView(context.label(context.getString(R.string.year_review_platform_companion_title), 13.5f, 700, c.inkPrimary))

        val pills = buildList {
            m?.plan?.takeIf(String::isNotBlank)?.let {
                add(context.getString(R.string.year_review_member_plan_pill, it.uppercase(Locale.US)) to true)
            }
            if ((m?.afdianMonthsInYear ?: 0) > 0) {
                add(context.getString(R.string.year_review_afdian_pill, numbers.format(m!!.afdianMonthsInYear)) to true)
            }
            val poolTotal = (m?.sharedPoolDispatches ?: 0) + (m?.sharedPoolBorrows ?: 0)
            if (poolTotal > 0) {
                add(context.getString(R.string.year_review_pool_pill, numbers.format(poolTotal)) to false)
            }
            if ((m?.referralInvited ?: 0) > 0 || (m?.referralRewardDays ?: 0) > 0) {
                add(
                    context.getString(
                        R.string.year_review_referral_pill,
                        numbers.format(m!!.referralInvited),
                        numbers.format(m.referralRewardDays),
                    ) to true,
                )
            }
            if (m?.hasCloudBackup == true) {
                add(context.getString(R.string.year_review_backup_pill) to false)
            }
        }
        if (pills.isNotEmpty()) {
            val flex = FlexboxLayout(context).apply { flexWrap = FlexWrap.WRAP }
            pills.forEach { (text, hl) ->
                flex.addView(
                    pillTag(text, c, highlight = hl),
                    FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                        marginEnd = context.dp(6)
                        topMargin = context.dp(8)
                    },
                )
            }
            compCard.addView(flex, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        if (versions.isNotEmpty()) {
            compCard.addView(
                context.label(context.getString(R.string.year_review_app_versions), 12f, 700, c.inkSecondary),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    topMargin = context.dp(if (pills.isNotEmpty()) 12 else 8)
                },
            )
            val vFlex = FlexboxLayout(context).apply { flexWrap = FlexWrap.WRAP }
            versions.forEachIndexed { idx, v ->
                vFlex.addView(
                    pillTag("v${v.version}", c, highlight = idx == 0),
                    FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                        marginEnd = context.dp(6)
                        topMargin = context.dp(6)
                    },
                )
            }
            compCard.addView(vFlex, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        column.addView(
            compCard,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) },
        )
        staggerTargets += compCard
    }
}

// ── 12. 本机收藏与关注画廊（本地 Room 镜像库） ─────────────────────────────────

internal fun YearInReviewStoryAdapter.PageHolder.bindLibrary(
    page: YearInReviewPage.Library,
    c: YearInReviewChapterColors,
) {
    addChapterHeader("ON-DEVICE LIBRARY", context.getString(R.string.year_review_library_title), c)

    val sub = context.label(context.getString(R.string.year_review_library_subtitle), 13.5f, 500, c.inkSecondary).apply {
        lineHeightRatio(1.45f)
    }
    column.addView(sub, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) })
    staggerTargets += sub

    val palette4 = spectrumColors(c)

    page.library?.let { lib ->
        val hero = storyCard(c, elevated = true, radiusDp = 24)
        hero.addView(context.label(context.getString(R.string.year_review_library_total), 13.5f, 600, c.inkSecondary))
        val bigNum = context.label(numbers.format(lib.totalWorks), 52f, 800, c.accent).apply {
            fontFeatureSettings = "tnum"
            letterSpacing = -0.03f
        }
        countUpTargets += bigNum to lib.totalWorks
        hero.addView(bigNum, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) })

        val metaPills = FlexboxLayout(context).apply { flexWrap = FlexWrap.WRAP }
        metaPills.addView(
            pillTag(
                context.getString(
                    R.string.year_review_library_split,
                    numbers.format(lib.publicCount),
                    numbers.format(lib.privateCount),
                ),
                c,
                highlight = true,
            ),
            FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginEnd = context.dp(6)
                topMargin = context.dp(6)
            },
        )
        if (lib.hdCount > 0) {
            metaPills.addView(
                pillTag(context.getString(R.string.year_review_hd_works_pill, numbers.format(lib.hdCount)), c),
                FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    marginEnd = context.dp(6)
                    topMargin = context.dp(6)
                },
            )
        }
        if (lib.invisibleCount > 0) {
            metaPills.addView(
                pillTag(context.getString(R.string.year_review_library_invisible_pill, numbers.format(lib.invisibleCount)), c),
                FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = context.dp(6) },
            )
        }
        hero.addView(metaPills, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) })

        addStackedLegendBlock(
            parent = hero,
            items = listOf(
                BreakdownEntry(context.getString(R.string.year_review_format_illust), lib.illustCount, palette4[0]),
                BreakdownEntry(context.getString(R.string.year_review_format_manga), lib.mangaCount, palette4[1]),
                BreakdownEntry(context.getString(R.string.year_review_format_ugoira), lib.ugoiraCount, palette4[2]),
                BreakdownEntry(context.getString(R.string.year_review_format_novel), lib.novelCount, palette4[3]),
            ),
            c = c,
            topMarginDp = 14,
        )?.let { v ->
            customAnimations += { v.playRevealAnimation() }
            finishCustomAnimations += { v.finishRevealImmediately() }
        }

        if (!page.hideR18 && (lib.r18Count > 0 || lib.r18gCount > 0)) {
            addStackedLegendBlock(
                parent = hero,
                items = listOf(
                    BreakdownEntry(context.getString(R.string.year_review_rating_all_ages), lib.allAgesCount, palette4[0]),
                    BreakdownEntry(context.getString(R.string.year_review_rating_r18), lib.r18Count, palette4[1]),
                    BreakdownEntry(context.getString(R.string.year_review_rating_r18g), lib.r18gCount, palette4[2]),
                ),
                c = c,
                topMarginDp = 12,
            )?.let { v ->
                customAnimations += { v.playRevealAnimation() }
                finishCustomAnimations += { v.finishRevealImmediately() }
            }
        }

        column.addView(hero, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(14) })
        staggerTargets += hero

        // 本地馆藏之最（可点击跳作品详情）
        val highlights = buildList {
            lib.mostPopularWork?.takeIf { it.isValidItem() }?.let { w ->
                val subText = w.totalBookmarks?.takeIf { it > 0 }?.let {
                    "${context.getString(R.string.year_review_most_popular_work)} · ${numbers.format(it)}"
                } ?: context.getString(R.string.year_review_most_popular_work)
                add(w to subText)
            }
            lib.longestWork?.takeIf { it.isValidItem() && lib.maxPages > 1 }?.let { w ->
                if (none { it.first.sameTargetAs(w) }) {
                    add(w to context.getString(R.string.year_review_longest_manga, numbers.format(lib.maxPages)))
                }
            }
            lib.longestNovel?.takeIf { it.isValidItem() && lib.maxNovelChars > 0 }?.let { w ->
                if (none { it.first.sameTargetAs(w) }) {
                    add(w to context.getString(R.string.year_review_longest_novel, numbers.format(lib.maxNovelChars)))
                }
            }
        }.take(2)
        highlights.forEach { (item, eyebrow) ->
            val row = compactWorkRow(item, eyebrow, c)
            column.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) })
            staggerTargets += row
        }

        if (lib.topTags.isNotEmpty()) {
            val tagCard = storyCard(c, radiusDp = 22, padH = 18, padV = 14)
            tagCard.addView(context.label(context.getString(R.string.year_review_top_tags), 12f, 700, c.inkSecondary))
            val flex = FlexboxLayout(context).apply { flexWrap = FlexWrap.WRAP }
            lib.topTags.take(8).forEachIndexed { idx, tag ->
                val label = tag.displayLabel()
                val kw = tag.searchKeyword()
                if (label.isBlank()) return@forEachIndexed
                val chip = pillTag("#$label", c, highlight = idx == 0).apply {
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { if (kw.isNotBlank()) callbacks.onTagClick(kw) }
                    pressScale()
                }
                flex.addView(
                    chip,
                    FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                        marginEnd = context.dp(6)
                        topMargin = context.dp(6)
                    },
                )
            }
            tagCard.addView(flex, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            column.addView(tagCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) })
            staggerTargets += tagCard
        }
    }

    page.following?.let { fl ->
        val followCard = storyCard(c, radiusDp = 22, padH = 18, padV = 16)
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(
            context.label(context.getString(R.string.year_review_library_following_title), 14f, 700, c.inkPrimary),
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
        )
        val flNum = context.label(numbers.format(fl.totalFollowing), 26f, 800, c.accent).apply {
            fontFeatureSettings = "tnum"
        }
        countUpTargets += flNum to fl.totalFollowing
        topRow.addView(flNum)
        followCard.addView(topRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        followCard.addView(
            context.label(
                context.getString(
                    R.string.year_review_library_following_split,
                    numbers.format(fl.publicFollowing),
                    numbers.format(fl.privateFollowing),
                    numbers.format(fl.cachedProfiles),
                ),
                12.5f,
                500,
                c.inkSecondary,
            ).apply { fontFeatureSettings = "tnum" },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) },
        )

        if (fl.illustArtists + fl.mangaArtists + fl.ugoiraArtists + fl.novelArtists > 0) {
            followCard.addView(
                context.label(context.getString(R.string.year_review_library_artist_types), 12f, 700, c.inkSecondary),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) },
            )
            addStackedLegendBlock(
                parent = followCard,
                items = listOf(
                    BreakdownEntry(context.getString(R.string.year_review_format_illust), fl.illustArtists, palette4[0]),
                    BreakdownEntry(context.getString(R.string.year_review_format_manga), fl.mangaArtists, palette4[1]),
                    BreakdownEntry(context.getString(R.string.year_review_format_ugoira), fl.ugoiraArtists, palette4[2]),
                    BreakdownEntry(context.getString(R.string.year_review_format_novel), fl.novelArtists, palette4[3]),
                ),
                c = c,
                topMarginDp = 6,
            )?.let { v ->
                customAnimations += { v.playRevealAnimation() }
                finishCustomAnimations += { v.finishRevealImmediately() }
            }
        }
        column.addView(followCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) })
        staggerTargets += followCard
    }
}

// ── 13. 阅读与本机沉淀（V3 小说/漫画阅读 · 本机下载 · 使用习惯） ────────────────

internal fun YearInReviewStoryAdapter.PageHolder.bindReading(
    page: YearInReviewPage.Reading,
    c: YearInReviewChapterColors,
) {
    addChapterHeader("READING & HABITS", context.getString(R.string.year_review_reading_title), c)

    // 1) V3 小说沉浸阅读
    page.reading?.novel?.let { n ->
        val card = storyCard(c, elevated = true, radiusDp = 24)
        card.addView(context.label(context.getString(R.string.year_review_novel_reading_title), 13.5f, 700, c.inkSecondary))
        card.addView(
            context.label(formatDurationMs(n.totalDurationMs), 34f, 800, c.accent).apply {
                fontFeatureSettings = "tnum"
                letterSpacing = -0.02f
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) },
        )

        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val openedCell = metricInlineCell(context.getString(R.string.year_review_reading_books_opened), c)
        openedCell.second.text = numbers.format(n.novelsOpened)
        val completedCell = metricInlineCell(context.getString(R.string.year_review_reading_books_completed), c)
        completedCell.second.text = numbers.format(n.novelsCompleted)
        val flipsCell = metricInlineCell(context.getString(R.string.year_review_reading_flips), c)
        flipsCell.second.text = numbers.format(n.totalFlips)
        row.addView(openedCell.first, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(completedCell.first, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(flipsCell.first, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        card.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) })

        val pills = FlexboxLayout(context).apply { flexWrap = FlexWrap.WRAP }
        if (n.totalCharsRead > 0L || n.activeDays > 0) {
            pills.addView(
                pillTag(
                    context.getString(
                        R.string.year_review_reading_chars_pill,
                        numbers.format(n.totalCharsRead),
                        numbers.format(n.activeDays),
                    ),
                    c,
                    highlight = true,
                ),
                FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    marginEnd = context.dp(6)
                    topMargin = context.dp(8)
                },
            )
        }
        if (n.bookmarksInYear + n.annotationsInYear + n.notesInYear > 0) {
            pills.addView(
                pillTag(
                    context.getString(
                        R.string.year_review_reading_notes_pill,
                        numbers.format(n.bookmarksInYear),
                        numbers.format(n.annotationsInYear),
                        numbers.format(n.notesInYear),
                    ),
                    c,
                ),
                FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = context.dp(8) },
            )
        }
        if (pills.childCount > 0) {
            card.addView(pills, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) })
        }
        column.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(16) })
        staggerTargets += card

        n.topNovelId?.takeIf { it > 0L && n.topNovelDurationMs > 0L }?.let { nid ->
            val topItem = YearInReviewItem(type = "novel", id = nid)
            val rowCard = compactWorkRow(
                topItem,
                context.getString(R.string.year_review_reading_top_novel, formatDurationMs(n.topNovelDurationMs)),
                c,
            )
            column.addView(rowCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) })
            staggerTargets += rowCard
        }
    }

    // 2) V3 漫画分镜阅读
    page.reading?.comic?.let { cm ->
        val card = storyCard(c, radiusDp = 22, padH = 18, padV = 16)
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(
            context.label(context.getString(R.string.year_review_comic_reading_title), 14f, 700, c.inkPrimary),
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
        )
        if (cm.totalDurationMs > 0L) {
            topRow.addView(pillTag(formatDurationMs(cm.totalDurationMs), c, highlight = true))
        }
        card.addView(topRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val openedCell = metricInlineCell(context.getString(R.string.year_review_reading_books_opened), c)
        openedCell.second.text = numbers.format(cm.comicsOpened)
        val completedCell = metricInlineCell(context.getString(R.string.year_review_reading_books_completed), c)
        completedCell.second.text = numbers.format(cm.comicsCompleted)
        val flipsCell = metricInlineCell(context.getString(R.string.year_review_reading_flips), c)
        flipsCell.second.text = numbers.format(cm.totalFlips)
        row.addView(openedCell.first, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(completedCell.first, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(flipsCell.first, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        card.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) })

        column.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) })
        staggerTargets += card

        cm.topComicId?.takeIf { it > 0L && cm.topComicDurationMs > 0L }?.let { cid ->
            val topItem = YearInReviewItem(type = "manga", id = cid)
            val rowCard = compactWorkRow(
                topItem,
                context.getString(R.string.year_review_reading_top_comic, formatDurationMs(cm.topComicDurationMs)),
                c,
            )
            column.addView(rowCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) })
            staggerTargets += rowCard
        }
    }

    // 3) 本机年度下载
    page.downloads?.let { dl ->
        val card = storyCard(c, radiusDp = 22, padH = 18, padV = 16)
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(
            context.label(context.getString(R.string.year_review_local_downloads_title), 14f, 700, c.inkPrimary),
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
        )
        val dlNum = context.label(numbers.format(dl.totalFiles), 24f, 800, c.accent).apply {
            fontFeatureSettings = "tnum"
        }
        countUpTargets += dlNum to dl.totalFiles
        topRow.addView(dlNum)
        card.addView(topRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        card.addView(
            context.label(
                context.getString(
                    R.string.year_review_local_downloads_summary,
                    numbers.format(dl.totalFiles),
                    numbers.format(dl.distinctWorks),
                    numbers.format(dl.activeDays),
                ),
                12.5f,
                500,
                c.inkSecondary,
            ).apply { fontFeatureSettings = "tnum" },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) },
        )

        if (dl.byMonth.size == 12 && dl.byMonth.any { it > 0 }) {
            val chart = YearInReviewMiniBarsView(context).apply {
                bind(
                    dl.byMonth.mapIndexed { idx, v -> YearInReviewMiniBarsView.Entry((idx + 1).toString(), v) },
                    c,
                    showTopValues = false,
                )
            }
            card.addView(
                chart,
                LinearLayout.LayoutParams(MATCH_PARENT, context.dp(84)).apply { topMargin = context.dp(10) },
            )
            customAnimations += { chart.playRevealAnimation() }
            finishCustomAnimations += { chart.finishRevealImmediately() }
        }

        column.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) })
        staggerTargets += card
    }

    // 4) 本机习惯与策展
    page.habits?.let { h ->
        val pills = buildList {
            if (h.searchesInYear > 0) {
                add(context.getString(R.string.year_review_habit_searches, numbers.format(h.searchesInYear)) to true)
            }
            if (h.pinnedQueriesCount > 0) {
                add(context.getString(R.string.year_review_habit_pinned, numbers.format(h.pinnedQueriesCount)) to false)
            }
            val wl = h.watchLaterIllusts + h.watchLaterNovels
            if (wl > 0) {
                add(context.getString(R.string.year_review_habit_watch_later, numbers.format(wl)) to false)
            }
            val mutes = h.mutedTags + h.mutedWorks + h.mutedUsers
            if (mutes > 0) {
                add(context.getString(R.string.year_review_habit_mutes, numbers.format(mutes)) to false)
            }
            if (h.synonymTargets > 0) {
                add(context.getString(R.string.year_review_habit_synonyms, numbers.format(h.synonymTargets)) to false)
            }
            if (h.chatMessagesSent > 0) {
                add(
                    context.getString(
                        R.string.year_review_habit_chat,
                        numbers.format(h.chatMessagesSent),
                        numbers.format(h.chatWorksShared),
                    ) to true,
                )
            }
        }
        if (pills.isNotEmpty() || h.pinnedKeywords.isNotEmpty()) {
            val card = storyCard(c, radiusDp = 22, padH = 18, padV = 16)
            card.addView(context.label(context.getString(R.string.year_review_local_habits_title), 13.5f, 700, c.inkPrimary))
            if (pills.isNotEmpty()) {
                val flex = FlexboxLayout(context).apply { flexWrap = FlexWrap.WRAP }
                pills.forEach { (text, hl) ->
                    flex.addView(
                        pillTag(text, c, highlight = hl),
                        FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                            marginEnd = context.dp(6)
                            topMargin = context.dp(8)
                        },
                    )
                }
                card.addView(flex, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }
            if (h.pinnedKeywords.isNotEmpty()) {
                val kwFlex = FlexboxLayout(context).apply { flexWrap = FlexWrap.WRAP }
                h.pinnedKeywords.take(6).forEach { kw ->
                    val chip = pillTag("#$kw", c, highlight = true).apply {
                        isClickable = true
                        isFocusable = true
                        setOnClickListener { callbacks.onTagClick(kw) }
                        pressScale()
                    }
                    kwFlex.addView(
                        chip,
                        FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                            marginEnd = context.dp(6)
                            topMargin = context.dp(8)
                        },
                    )
                }
                card.addView(kwFlex, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) })
            }
            column.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) })
            staggerTargets += card
        }
    }
}

// ── 共享比例条 + 图例小组件 ───────────────────────────────────────────────────

private data class BreakdownEntry(
    val label: String,
    val count: Int,
    val color: Int,
)

private fun spectrumColors(c: YearInReviewChapterColors): List<Int> {
    val c1 = c.accentFill
    val c2 = c.chartSecondary
    val c3 = ColorUtils.blendARGB(c.accentFill, c.sparkle, 0.55f)
    val c4 = ColorUtils.blendARGB(c.chartSecondary, c.inkSecondary, 0.45f)
    return listOf(c1, c2, c3, c4)
}

private fun YearInReviewStoryAdapter.PageHolder.addStackedLegendBlock(
    parent: LinearLayout,
    items: List<BreakdownEntry>,
    c: YearInReviewChapterColors,
    topMarginDp: Int = 8,
): YearInReviewStackedBarView? {
    val positive = items.filter { it.count > 0 }
    val total = positive.sumOf { it.count }
    if (total <= 0) return null

    val bar = YearInReviewStackedBarView(context).apply {
        bind(positive.map { YearInReviewStackedBarView.Segment(it.count, it.color) }, c.chartTrack)
    }
    parent.addView(
        bar,
        LinearLayout.LayoutParams(MATCH_PARENT, context.dp(10)).apply { topMargin = context.dp(topMarginDp) },
    )

    val percentages = computeBalancedPercentages(positive.map { it.count })
    val legend = FlexboxLayout(context).apply { flexWrap = FlexWrap.WRAP }
    positive.forEachIndexed { idx, entry ->
        val pct = percentages[idx]
        val itemRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        itemRow.addView(
            View(context).apply {
                background = shape(999f, entry.color)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(context.dp(8), context.dp(8)).apply { marginEnd = context.dp(5) },
        )
        itemRow.addView(
            context.label("${entry.label} ${numbers.format(entry.count)} ($pct%)", 12f, 600, c.inkSecondary).apply {
                fontFeatureSettings = "tnum"
                maxLines = 1
                TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                    this,
                    10,
                    12,
                    1,
                    TypedValue.COMPLEX_UNIT_SP,
                )
            },
        )
        legend.addView(
            itemRow,
            FlexboxLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginEnd = context.dp(12)
                topMargin = context.dp(7)
            },
        )
    }
    parent.addView(legend, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    return bar
}

internal fun computeBalancedPercentages(counts: List<Int>): List<Int> {
    val total = counts.sumOf { it.coerceAtLeast(0) }
    if (total <= 0 || counts.isEmpty()) return counts.map { 0 }
    val exact = counts.map { (it.coerceAtLeast(0) * 100.0) / total }
    val floors = exact.map { kotlin.math.floor(it).toInt() }.toMutableList()
    var remainder = (100 - floors.sum()).coerceAtLeast(0)
    val order = exact.indices.sortedByDescending { exact[it] - floors[it] }
    var cursor = 0
    while (remainder > 0 && order.isNotEmpty()) {
        floors[order[cursor % order.size]]++
        remainder--
        cursor++
    }
    return floors.mapIndexed { idx, pct ->
        if (counts[idx] > 0 && pct == 0) 1 else pct
    }
}
