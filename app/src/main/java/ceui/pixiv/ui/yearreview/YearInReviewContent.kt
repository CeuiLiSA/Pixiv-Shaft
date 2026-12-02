package ceui.pixiv.ui.yearreview

import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Space
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.os.ConfigurationCompat
import androidx.core.view.ViewCompat
import ceui.lisa.R
import ceui.pixiv.shaftapi.YearInReviewItem
import ceui.pixiv.shaftapi.YearInReviewMonth
import ceui.pixiv.shaftapi.YearInReviewPreferences
import ceui.pixiv.shaftapi.YearInReviewReport
import ceui.pixiv.shaftapi.YearInReviewSource
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.card
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.pillButton
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import java.text.DateFormat
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal class YearInReviewContent(
    private val root: LinearLayout,
    private val onLogin: () -> Unit,
    private val onRetry: () -> Unit,
    private val onItem: (YearInReviewItem) -> Unit,
    private val onArtist: (Long) -> Unit,
) {
    private val context = root.context
    private val palette = V3Palette.from(context)
    private val locale = ConfigurationCompat.getLocales(context.resources.configuration)[0] ?: Locale.getDefault()
    private val numbers = NumberFormat.getIntegerInstance(locale)
    private val date = DateFormat.getDateInstance(DateFormat.MEDIUM, locale).apply {
        timeZone = TimeZone.getTimeZone("Asia/Shanghai")
    }
    private val monthFormat = SimpleDateFormat("LLL", locale)
    private val calendar = Calendar.getInstance(locale).apply { set(Calendar.DAY_OF_MONTH, 1) }
    private var renderedState: YearInReviewState? = null

    fun render(state: YearInReviewState) {
        if (renderedState === state) return
        renderedState = state
        root.removeAllViews()
        when (state) {
            YearInReviewState.Loading -> root.addView(
                ProgressBar(context).apply {
                    contentDescription = context.getString(R.string.loading_text)
                },
                LinearLayout.LayoutParams(context.dp(36), context.dp(36)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    topMargin = context.dp(48)
                }
            )
            YearInReviewState.SignedOut -> panel {
                heading(context.getString(R.string.year_review_sign_in))
                addView(context.pillButton(context.getString(R.string.go_to_login), action = onLogin), actionParams())
            }
            is YearInReviewState.Failed -> panel {
                heading(context.getString(state.message))
                addView(context.pillButton(context.getString(R.string.retry), action = onRetry), actionParams())
            }
            is YearInReviewState.Ready -> showReport(state.report)
        }
    }

    private fun showReport(report: YearInReviewReport) {
        val browseSource = report.sources?.browsing
        val actionSource = report.sources?.actions
        panel {
            background = palette.seriesStripBg(context.dpF(26f))
            heading(context.getString(R.string.year_review_hero, report.year), size = 30f)
            report.period?.let { body(context.getString(R.string.year_review_as_of, date.format(Date(it.asOf)))) }
        }
        panel(R.string.year_review_browsing) {
            val browsing = report.browsing
            if (browsing == null) {
                sourceMessage(browseSource)
            } else {
                metric(R.string.year_review_history_records, browsing.records)
                metric(R.string.year_review_active_days, browsing.activeDays)
                metric(R.string.year_review_longest_streak, browsing.longestStreak)
                if (browsing.records == 0) body(context.getString(R.string.year_review_empty_browsing))
                coverage(browseSource)
                highlight(R.string.year_review_latest_view, browsing.latest)
                browsing.mostRevisited.orEmpty().take(3).forEach { highlight(R.string.year_review_revisited, it) }
            }
        }
        panel(R.string.year_review_actions) {
            val actions = report.actions
            val totals = actions?.totals
            if (actions == null || totals == null) {
                sourceMessage(actionSource)
            } else {
                metric(R.string.year_review_bookmarks, totals.bookmark)
                metric(R.string.year_review_downloads, totals.download)
                metric(R.string.year_review_follows, totals.follow)
                metric(R.string.year_review_unbookmarks, totals.unbookmark)
                metric(R.string.year_review_unfollows, totals.unfollow)
                coverage(actionSource)
                highlight(R.string.year_review_first_bookmark, actions.firstBookmark)
                if (actions.latestBookmark?.id != actions.firstBookmark?.id ||
                    actions.latestBookmark?.type != actions.firstBookmark?.type
                ) {
                    highlight(R.string.year_review_latest_bookmark, actions.latestBookmark)
                }
            }
        }

        report.overlap?.let { overlap ->
            panel(R.string.year_review_overlap) {
                metric(R.string.year_review_browsed_bookmarked, overlap.browsedAndBookmarkedWorks)
                metric(R.string.year_review_browsed_downloaded, overlap.browsedAndDownloadedWorks)
                metric(R.string.year_review_browsed_followed, overlap.browsedAndFollowedCreators)
            }
        }
        preferences(R.string.year_review_browsing_favorites, report.browsing?.preferences)
        preferences(R.string.year_review_bookmark_favorites, report.actions?.preferences)
        showMonths(report.months.orEmpty())
    }

    private fun LinearLayout.sourceMessage(source: YearInReviewSource?) {
        val message = when (source?.status) {
            "disabled" -> R.string.year_review_source_disabled
            "pending" -> R.string.year_review_source_pending
            "not_linked" -> R.string.year_review_source_not_linked
            "no_coverage" -> R.string.year_review_source_no_coverage
            else -> R.string.year_review_source_unavailable
        }
        body(context.getString(message))
        if (message == R.string.year_review_source_pending || message == R.string.year_review_source_unavailable) {
            addView(context.pillButton(context.getString(R.string.retry), primary = false, action = onRetry), actionParams())
        }
    }

    private fun LinearLayout.coverage(source: YearInReviewSource?) {
        val since = source?.countedSince ?: return
        body(
            context.getString(
                if (source.truncated) R.string.year_review_truncated else R.string.year_review_counted_since,
                date.format(Date(since)),
            )
        )
    }

    private fun LinearLayout.highlight(@StringRes heading: Int, item: YearInReviewItem?) {
        if (item == null || item.id <= 0) return
        body(context.getString(heading))
        val name = item.title?.takeIf(String::isNotBlank) ?: item.name?.takeIf(String::isNotBlank)
            ?: context.getString(R.string.year_review_item_fallback, item.id.toString())
        val text = item.retainedViewCount?.let {
            context.getString(R.string.year_review_retained_views, name, numbers.format(it))
        } ?: name
        addAction(text) { onItem(item) }
    }

    private fun preferences(@StringRes heading: Int, data: YearInReviewPreferences?) {
        val artists = data?.topArtists.orEmpty().filter { it.id > 0 && !it.name.isNullOrBlank() }.take(3)
        val tags = data?.topTags.orEmpty().mapNotNull { tag ->
            tag.translation?.takeIf(String::isNotBlank) ?: tag.name?.takeIf(String::isNotBlank)
        }.take(5)
        if (artists.isEmpty() && tags.isEmpty()) return
        panel(heading) {
            artists.forEach { artist ->
                artist.name?.let { name -> addAction(name) { onArtist(artist.id) } }
            }
            if (tags.isNotEmpty()) body(tags.joinToString(" · "))
        }
    }

    private fun showMonths(months: List<YearInReviewMonth>) {
        val covered = months.filter { it.month in 1..12 && (it.browsing != null || it.actions != null) }
        if (covered.isEmpty()) return
        val max = covered.maxOf { maxOf(it.browsing ?: 0, it.actions?.bookmark ?: 0) }.coerceAtLeast(1)
        panel(R.string.year_review_monthly) {
            for (month in covered) {
                calendar.set(Calendar.MONTH, month.month - 1)
                body(
                    context.getString(
                        R.string.year_review_month_detail,
                        monthFormat.format(calendar.time),
                        month.browsing?.let(numbers::format) ?: "—",
                        month.actions?.bookmark?.let(numbers::format) ?: "—",
                    )
                )
                bar(month.browsing, max, palette.textAccent)
                bar(month.actions?.bookmark, max, palette.textSecondary)
            }
        }
    }

    private fun LinearLayout.bar(value: Int?, max: Int, color: Int) {
        if (value == null || value <= 0) return
        addView(
            LinearLayout(context).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                addView(
                    View(context).apply {
                        background = shape(context.dpF(3f), color)
                    },
                    LinearLayout.LayoutParams(0, MATCH_PARENT, value.toFloat())
                )
                if (value < max) addView(Space(context), LinearLayout.LayoutParams(0, MATCH_PARENT, (max - value).toFloat()))
            },
            LinearLayout.LayoutParams(MATCH_PARENT, context.dp(3)).apply { topMargin = context.dp(3) }
        )
    }

    private fun panel(@StringRes heading: Int? = null, content: LinearLayout.() -> Unit) {
        root.addView(
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = context.card()
                val padding = context.dp(18)
                setPadding(padding, padding, padding, padding)
                heading?.let { heading(context.getString(it)) }
                content()
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(12) }
        )
    }

    private fun LinearLayout.heading(text: String, size: Float = 18f) {
        addView(
            context.label(text, size, 700).apply {
                lineHeightRatio(1.22f)
                ViewCompat.setAccessibilityHeading(this, true)
            }
        )
    }

    private fun LinearLayout.body(text: String) {
        addView(
            context.label(text, 13f, 400, palette.textSecondary).apply {
                lineHeightRatio(1.3f)
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) }
        )
    }

    private fun LinearLayout.metric(@StringRes name: Int, count: Int) {
        addView(
            LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    context.label(context.getText(name), 14f, 500).apply { lineHeightRatio(1.25f) },
                    LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                )
                addView(
                    context.label(numbers.format(count), 19f, 700, palette.textAccent).apply {
                        fontFeatureSettings = "tnum"
                    },
                    LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = context.dp(12) }
                )
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) }
        )
    }

    private fun LinearLayout.addAction(text: String, action: () -> Unit) {
        addView(
            context.label(text, 14f, 600, palette.textAccent).apply {
                lineHeightRatio(1.25f)
                minHeight = context.dp(48)
                gravity = Gravity.CENTER_VERTICAL
                background = context.ripple(null, shape(context.dpF(12f), Color.WHITE))
                val chevron = AppCompatResources.getDrawable(context, R.drawable.ic_v3_chevron_24)?.mutate()
                chevron?.setTint(palette.textAccent)
                setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, chevron, null)
                compoundDrawablePadding = context.dp(8)
                isFocusable = true
                setOnClickListener { action() }
                pressScale()
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        )
    }

    private fun actionParams() = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
        topMargin = context.dp(12)
    }
}
