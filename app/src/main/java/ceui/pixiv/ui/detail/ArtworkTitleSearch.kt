package ceui.pixiv.ui.detail

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.GestureDetector
import android.view.MotionEvent
import android.widget.TextView
import ceui.lisa.R
import ceui.lisa.activities.SearchActivity
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.utils.Common
import ceui.lisa.utils.Params
import ceui.pixiv.api.model.Illust
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.search.v3.IllustContentType
import ceui.pixiv.ui.search.v3.SearchTarget
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.haptic.WitHaptics

/**
 * 作品/漫画标题搜索词提取器：
 * - [fullTitle]：规整空白后的完整标题；
 * - [coreTitle]：剥离尾部常见话号/卷号/状态后缀（如 `第3話`、`#12`、`(2)`、`Ep.5`、`その3`、`前編`、
 *   `【完結】`、`1/3`、`③`）后的主标题；若无可安全剥离的后缀或剩余不足 2 个有效字符则为 `null`，
 *   避免误切 `Persona 5`、`FF14`、`2026`、`第1話` 等本身就是主体的标题。
 */
object TitleSearchQueryResolver {

    data class TitleQueries(
        val fullTitle: String,
        val coreTitle: String?,
    )

    private val whitespaceRegex = Regex("[\\r\\n\\t\\u3000\\s]+")

    private val trailingBracketSuffixRegex = Regex(
        """\s*[【\[（(]\s*(?:第?\s*[0-9０-９一二三四五六七八九十百千]+\s*[話话回章幕巻卷編编部]?|[#＃]\s*[0-9０-９]+|No\.?\s*[0-9０-９]+|(?:ep|episode|ch|chap|chapter|vol|part)\.?\s*[0-9０-９]+|[0-9０-９]+\s*/\s*[0-9０-９]+|(?:前|中|後|后)[編编篇話话]|続|续|完[結结]?|番外[編编篇]?|[①-⑳])\s*[】\]）)]$""",
        RegexOption.IGNORE_CASE,
    )

    // 使用显式 BMP 字符区间而非 \p{IsHan}/\p{IsHiragana}/\p{IsKatakana}：
    // 桌面 JVM 与 Android ICU4C 对 Unicode 属性前缀不兼容（\p{IsHan} 在 Android 真机必抛 PatternSyntaxException），
    // 同时覆盖长音符「ー」(U+30FC)、叠字符「々」(U+3005) 与韩文音节。
    private val trailingEpisodeSuffixRegex = Regex(
        """(?:\s+|(?<=[\u3400-\u4DBF\u4E00-\u9FFF\u3040-\u309F\u30A0-\u30FF\u3005\u30FC\uAC00-\uD7AF\uFF66-\uFF9F】\]）)』」]))(?:第\s*[0-9０-９一二三四五六七八九十百千]+\s*[話话回章幕巻卷編编部]|(?:其の|その)\s*[0-9０-９一二三四五六七八九十百千]+|[#＃]\s*[0-9０-９]+|No\.?\s*[0-9０-９]+|(?:ep|episode|ch|chap|chapter|vol|part)\.?\s*[0-9０-９]+|[①-⑳]|(?:前|中|後|后)[編编篇])$""",
        RegexOption.IGNORE_CASE,
    )

    private val trailingFractionSuffixRegex = Regex("""\s+[0-9０-９]+\s*/\s*[0-9０-９]+$""")

    private val trailingSeparatorRegex = Regex("""[\s\-—–・·:：/~〜]+$""")

    private const val MIN_CORE_CODE_POINTS = 2

    fun resolve(rawTitle: String?): TitleQueries? {
        val full = rawTitle
            ?.replace(whitespaceRegex, " ")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null

        var candidate = full
        repeat(3) {
            val next = stripOnce(candidate)
            if (next == candidate) return@repeat
            candidate = next
        }

        val core = candidate
            .takeIf { it != full && nonWhitespaceCodePointCount(it) >= MIN_CORE_CODE_POINTS }
        return TitleQueries(fullTitle = full, coreTitle = core)
    }

    private fun stripOnce(input: String): String {
        val stripped = when {
            trailingBracketSuffixRegex.containsMatchIn(input) ->
                trailingBracketSuffixRegex.replace(input, "")
            trailingEpisodeSuffixRegex.containsMatchIn(input) ->
                trailingEpisodeSuffixRegex.replace(input, "")
            trailingFractionSuffixRegex.containsMatchIn(input) ->
                trailingFractionSuffixRegex.replace(input, "")
            else -> input
        }
        if (stripped == input) return input
        return trailingSeparatorRegex.replace(stripped, "").trim()
    }

    private fun nonWhitespaceCodePointCount(text: String): Int {
        var count = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (!Character.isWhitespace(cp)) count++
            i += Character.charCount(cp)
        }
        return count
    }
}

sealed interface TitleSearchAction {
    data class SearchByTitle(val query: String, val mangaOnly: Boolean) : TitleSearchAction
    data class OpenSeries(val seriesId: Long, val seriesTitle: String) : TitleSearchAction
    data class CopyTitle(val title: String) : TitleSearchAction
}

data class TitleSearchMenuItem(
    val label: String,
    val action: TitleSearchAction,
)

/**
 * 组装点击作品/漫画标题后展示的菜单项列表（纯数据构建，便于单测）。
 */
fun buildTitleSearchMenuItems(
    context: Context,
    illust: Illust,
    includeSeriesShortcut: Boolean = true,
): List<TitleSearchMenuItem> {
    val queries = TitleSearchQueryResolver.resolve(illust.title) ?: return emptyList()
    val items = mutableListOf<TitleSearchMenuItem>()
    val isManga = illust.isManga()

    if (isManga) {
        if (queries.coreTitle != null) {
            items += TitleSearchMenuItem(
                label = context.getString(R.string.v3_title_search_series_manga, queries.coreTitle),
                action = TitleSearchAction.SearchByTitle(queries.coreTitle, mangaOnly = true),
            )
            items += TitleSearchMenuItem(
                label = context.getString(R.string.v3_title_search_full_manga, queries.fullTitle),
                action = TitleSearchAction.SearchByTitle(queries.fullTitle, mangaOnly = true),
            )
            items += TitleSearchMenuItem(
                label = context.getString(R.string.v3_title_search_all_artworks, queries.coreTitle),
                action = TitleSearchAction.SearchByTitle(queries.coreTitle, mangaOnly = false),
            )
        } else {
            items += TitleSearchMenuItem(
                label = context.getString(R.string.v3_title_search_manga, queries.fullTitle),
                action = TitleSearchAction.SearchByTitle(queries.fullTitle, mangaOnly = true),
            )
            items += TitleSearchMenuItem(
                label = context.getString(R.string.v3_title_search_all_artworks, queries.fullTitle),
                action = TitleSearchAction.SearchByTitle(queries.fullTitle, mangaOnly = false),
            )
        }
    } else {
        if (queries.coreTitle != null) {
            items += TitleSearchMenuItem(
                label = context.getString(R.string.v3_title_search_series_all, queries.coreTitle),
                action = TitleSearchAction.SearchByTitle(queries.coreTitle, mangaOnly = false),
            )
            items += TitleSearchMenuItem(
                label = context.getString(R.string.v3_title_search_full_all, queries.fullTitle),
                action = TitleSearchAction.SearchByTitle(queries.fullTitle, mangaOnly = false),
            )
        } else {
            items += TitleSearchMenuItem(
                label = context.getString(R.string.v3_title_search_exact, queries.fullTitle),
                action = TitleSearchAction.SearchByTitle(queries.fullTitle, mangaOnly = false),
            )
        }
    }

    if (includeSeriesShortcut) {
        val series = illust.series
        val seriesTitle = series?.title?.trim()
        if (series != null && series.id > 0L && !seriesTitle.isNullOrEmpty()) {
            items += TitleSearchMenuItem(
                label = context.getString(R.string.v3_title_search_open_series, seriesTitle),
                action = TitleSearchAction.OpenSeries(series.id, seriesTitle),
            )
        }
    }

    items += TitleSearchMenuItem(
        label = context.getString(R.string.v3_title_copy),
        action = TitleSearchAction.CopyTitle(queries.fullTitle),
    )
    return items
}

fun buildTitleSearchIntent(
    context: Context,
    query: String,
    mangaOnly: Boolean,
): Intent = Intent(context, SearchActivity::class.java).apply {
    putExtra(Params.KEY_WORD, query)
    putExtra(Params.INDEX, 0)
    putExtra(Params.SEARCH_TYPE, SearchTarget.TitleAndCaption.apiValue)
    if (mangaOnly) {
        putExtra(Params.CONTENT_TYPE, IllustContentType.Manga.apiValue)
    }
}

fun executeTitleSearchAction(context: Context, action: TitleSearchAction) {
    when (action) {
        is TitleSearchAction.SearchByTitle -> {
            context.startActivity(buildTitleSearchIntent(context, action.query, action.mangaOnly))
        }
        is TitleSearchAction.OpenSeries -> {
            val intent = Intent(context, TemplateActivity::class.java).apply {
                putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.MANGA_SERIES_DETAIL.key)
                putExtra(IllustSeriesFragment.ARG_SERIES_ID, action.seriesId)
            }
            context.startActivity(intent)
        }
        is TitleSearchAction.CopyTitle -> {
            Common.copy(context, action.title)
        }
    }
}

fun showArtworkTitleSearchMenu(
    context: Context,
    illust: Illust,
    includeSeriesShortcut: Boolean = true,
) {
    val queries = TitleSearchQueryResolver.resolve(illust.title) ?: return
    val items = buildTitleSearchMenuItems(context, illust, includeSeriesShortcut)
    if (items.isEmpty()) return
    WitDialog.MenuDialogBuilder(context)
        .setTitle(queries.fullTitle)
        .addItems(items.map { it.label }.toTypedArray()) { dialog, which ->
            dialog.dismiss()
            items.getOrNull(which)?.let { executeTitleSearchAction(context, it.action) }
        }
        .show()
}

/**
 * 为 `textIsSelectable = true` 的标题 TextView 挂载单次轻点回调：
 * Android 原生 `View.onTouchEvent` 在 `focusableInTouchMode` 首次获焦时会吃掉第一下 `OnClickListener`，
 * 通过 `GestureDetector.onSingleTapUp`（且按落时无选中态）让首击即刻响应，同时完整保留长按划词复制、
 * 点击取消选中以及 RecyclerView 滑动不误触。
 */
@SuppressLint("ClickableViewAccessibility")
fun bindSelectableTitleTap(
    titleView: TextView,
    enabled: Boolean,
    onTap: () -> Unit,
) {
    if (!enabled) {
        titleView.setOnTouchListener(null)
        titleView.setOnClickListener(null)
        return
    }
    var lastHandledAtMs = -1L
    var hadSelectionOnDown = false
    val dispatch = {
        val now = SystemClock.uptimeMillis()
        if (lastHandledAtMs < 0L || now - lastHandledAtMs >= 250L) {
            lastHandledAtMs = now
            WitHaptics.tick(titleView)
            onTap()
        }
    }
    val detector = GestureDetector(
        titleView.context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (!hadSelectionOnDown && !titleView.hasSelection()) {
                    dispatch()
                }
                return false
            }
        },
    )
    titleView.setOnTouchListener { _, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> hadSelectionOnDown = titleView.hasSelection()
            MotionEvent.ACTION_CANCEL -> hadSelectionOnDown = false
        }
        detector.onTouchEvent(event)
        false
    }
    titleView.setOnClickListener {
        val suppressForSelectionDismiss = hadSelectionOnDown
        hadSelectionOnDown = false
        if (!suppressForSelectionDismiss && !titleView.hasSelection()) {
            dispatch()
        }
    }
}
