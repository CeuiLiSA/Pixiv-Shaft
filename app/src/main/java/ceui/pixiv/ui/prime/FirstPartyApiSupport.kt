package ceui.pixiv.ui.prime

import android.content.Context
import android.text.format.DateUtils
import ceui.lisa.R
import ceui.lisa.network.ShaftApiV2Client
import ceui.pixiv.ui.search.SearchRiskPolicy
import ceui.pixiv.ui.usage.MembershipTier
import ceui.pixiv.utils.DateParse
import java.util.Locale
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import retrofit2.HttpException

/** 主站 `/v1/corpus/works` 的作品类型枚举（无单独 `manga`，`illust` 含插画与漫画）。 */
enum class CorpusWorkKind(val apiValue: String) {
    ILLUST("illust"),
    NOVEL("novel"),
    ;

    companion object {
        fun fromApi(raw: String?): CorpusWorkKind =
            if (raw == NOVEL.apiValue) NOVEL else ILLUST
    }
}

/**
 * 主站 `/v1/corpus/works` 的排序枚举。
 * - `roam` 仅在全库（[CorpusSelector.All]）下生效，带选择器时回退到 `popular`；
 * - `shelf` 仅在关键词（[CorpusSelector.Keyword]）下生效，未传 `keyword` 时回退到 `popular`。
 */
enum class CorpusWorkSort(val apiValue: String) {
    ROAM("roam"),
    POPULAR("popular"),
    NEW("new"),
    SHELF("shelf"),
    ;

    fun effectiveFor(selector: CorpusSelector): CorpusWorkSort = when {
        this == ROAM && selector !is CorpusSelector.All -> POPULAR
        this == SHELF && selector !is CorpusSelector.Keyword -> POPULAR
        else -> this
    }

    companion object {
        fun defaultFor(selector: CorpusSelector): CorpusWorkSort =
            if (selector is CorpusSelector.All) ROAM else POPULAR

        fun fromApi(raw: String?): CorpusWorkSort = when (raw) {
            ROAM.apiValue -> ROAM
            NEW.apiValue -> NEW
            SHELF.apiValue -> SHELF
            else -> POPULAR
        }
    }
}

/**
 * `/v1/corpus/works` 的互斥选择器。
 * 服务端严格要求 `artist` / `tag` / `keyword` 至多传一个，使用密封类型在编译期杜绝 `400 one_selector_only`。
 */
sealed interface CorpusSelector {
    data object All : CorpusSelector
    data class Tag(val value: String) : CorpusSelector
    data class Keyword(val value: String) : CorpusSelector
    data class Artist(val userId: Long) : CorpusSelector
}

/** 提交搜索词的强类型校验结果：空词、超长、非法控制字符、风控拦截各自明确提示。 */
sealed interface FirstPartyQueryValidation {
    data class Valid(val query: String) : FirstPartyQueryValidation
    data object Empty : FirstPartyQueryValidation
    data class TooLong(val maxChars: Int) : FirstPartyQueryValidation
    data object InvalidCharacters : FirstPartyQueryValidation
    data class Withheld(val query: String) : FirstPartyQueryValidation
}

/** 第一方后端（pixshaft-api + shaft-api-v2）参数校验、安全分页与权益判定纯逻辑集合。 */
object FirstPartyApiSupport {

    const val V2_MAX_QUERY_CHARS = 64
    const val CORPUS_MAX_SELECTOR_CHARS = 128
    const val CORPUS_PAGE_SIZE = 30
    const val V2_PAGE_SIZE = 30
    const val V2_MAX_OFFSET = 10_000
    const val MAX_MIN_BOOKMARKS = 999_999_999
    const val TOPIC_AUTHORS_STRIP_LIMIT = 8
    const val TOPIC_AUTHORS_PAGE_LIMIT = 15

    /** 收藏门槛快捷档位（0 表示不限）。 */
    val BOOKMARK_THRESHOLDS: IntArray = intArrayOf(0, 1_000, 5_000, 10_000, 30_000)

    fun containsControlChars(text: String): Boolean =
        text.any { ch -> ch.code < 0x20 || ch.code == 0x7F }

    fun validateQuery(
        raw: String?,
        maxUtf16: Int,
        checkRisk: Boolean = true,
    ): FirstPartyQueryValidation {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return FirstPartyQueryValidation.Empty
        if (containsControlChars(trimmed)) return FirstPartyQueryValidation.InvalidCharacters
        if (trimmed.length > maxUtf16) return FirstPartyQueryValidation.TooLong(maxUtf16)
        if (checkRisk && SearchRiskPolicy.shouldWithhold(trimmed)) {
            return FirstPartyQueryValidation.Withheld(trimmed)
        }
        return FirstPartyQueryValidation.Valid(trimmed)
    }

    suspend fun validateQueryOffMain(
        raw: String?,
        maxUtf16: Int,
    ): FirstPartyQueryValidation {
        if (!SearchRiskPolicy.isWarmedUp()) {
            withContext(Dispatchers.Default) { SearchRiskPolicy.warmUp() }
        }
        return validateQuery(raw, maxUtf16, checkRisk = true)
    }

    fun normalizeCorpusSelectorText(raw: String?, checkRisk: Boolean = true): String? =
        (validateQuery(raw, CORPUS_MAX_SELECTOR_CHARS, checkRisk) as? FirstPartyQueryValidation.Valid)?.query

    fun normalizeV2Tag(raw: String?, checkRisk: Boolean = true): String? =
        (validateQuery(raw, V2_MAX_QUERY_CHARS, checkRisk) as? FirstPartyQueryValidation.Valid)?.query

    fun normalizeMinBookmarks(value: Int?): Int? {
        if (value == null || value <= 0) return null
        return value.coerceAtMost(MAX_MIN_BOOKMARKS)
    }

    fun validateArtistId(userId: Long): Long? = userId.takeIf { it > 0L }

    /**
     * 为「漫游」全库与「频道 / 发现首屏」生成正 31-bit 随机 seed（`1..Int.MAX_VALUE`），
     * 并确保连续两次进入或下拉刷新不会命中同一个 seed。
     */
    fun nextRoamSeed(previous: Int? = null, random: Random = Random.Default): Int {
        var candidate = random.nextInt(1, Int.MAX_VALUE)
        if (previous != null && candidate == previous) {
            candidate = if (candidate == Int.MAX_VALUE) 1 else candidate + 1
        }
        return candidate
    }

    /**
     * 主站珍藏库 `/v1/corpus/works` 是否允许非 MAX 用户拿到首屏预览（至多 30 条）。
     * 默认首页（全库 `roam` / `popular`，或标签 / 关键词 / 画师 `popular`，插画 + 无门槛 + 无 AI 筛选）
     * 均允许首屏预览，并在第一页底部展示与发现页榜单一致的升级引导卡；翻页、小说或其余筛选切片需 MAX。
     */
    fun corpusWorksAllowsPreview(
        selector: CorpusSelector,
        kind: CorpusWorkKind,
        sort: CorpusWorkSort,
        minBookmarks: Int?,
        excludeAi: Boolean,
        isFirstPage: Boolean,
    ): Boolean =
        isFirstPage &&
            kind == CorpusWorkKind.ILLUST &&
            (sort == CorpusWorkSort.POPULAR || (sort == CorpusWorkSort.ROAM && selector is CorpusSelector.All)) &&
            (minBookmarks == null || minBookmarks <= 0) &&
            !excludeAi

    /**
     * V2 `/api/v1/discover/most-bookmarked` 组合条件的最低权益档位：
     * - 含 `year` -> MAX；
     * - 含 `month` / `tag` / `length` -> PRO；
     * - 仅 `q` / `type` / `ai` / `restrict` -> FREE。
     */
    fun v2WorksRequiredTier(
        month: String?,
        year: String?,
        tag: String?,
        length: String?,
    ): MembershipTier = when {
        !year.isNullOrBlank() -> MembershipTier.MAX
        !month.isNullOrBlank() || !tag.isNullOrBlank() || !length.isNullOrBlank() -> MembershipTier.PRO
        else -> MembershipTier.FREE
    }

    /** V2 `/api/v1/discover/artists` 的最低权益档位：`sort=avg` 需 MAX，`sort=total` 免费。 */
    fun v2ArtistsRequiredTier(sort: String?): MembershipTier =
        if (sort == "avg") MembershipTier.MAX else MembershipTier.FREE

    /**
     * 校验 V2 翻页返回的 `next_url`：必须与当前 `ShaftApiV2Client.BASE_URL` 同源且命中预期路径，
     * 同时防止 `offset > 10000` 触发 `400 offset_too_large` 或跨源泄漏票据。
     */
    fun validateV2NextUrl(
        nextUrl: String?,
        expectedRelativePath: String,
        baseUrl: String = ShaftApiV2Client.BASE_URL,
    ): String? {
        val raw = nextUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val base: HttpUrl = baseUrl.toHttpUrlOrNull() ?: return null
        val candidate: HttpUrl = raw.toHttpUrlOrNull() ?: return null
        if (candidate.scheme != base.scheme ||
            candidate.host != base.host ||
            candidate.port != base.port
        ) {
            return null
        }
        val expectedPath = buildString {
            append(base.encodedPath.trimEnd('/'))
            append('/')
            append(expectedRelativePath.trimStart('/'))
        }
        if (candidate.encodedPath != expectedPath) return null
        val offset = candidate.queryParameter("offset")?.toIntOrNull()
        if (offset != null && (offset < 0 || offset > V2_MAX_OFFSET)) return null
        return raw
    }

    /** 从 HTTP 429 / 503 解析 `Retry-After` 等待毫秒数（上限 60s）。 */
    fun parseRetryAfterMs(
        throwable: Throwable,
        default503Ms: Long = 15_000L,
        maxMs: Long = 60_000L,
    ): Long? {
        val http = throwable as? HttpException ?: return null
        if (http.code() != 429 && http.code() != 503) return null
        val header = http.response()?.headers()?.get("Retry-After")?.trim()
        val seconds = header?.toLongOrNull()
        if (seconds != null && seconds > 0L) {
            return (seconds * 1_000L).coerceIn(1_000L, maxMs)
        }
        return if (http.code() == 503) default503Ms else null
    }

    fun formatCompactCount(value: Long?): String {
        if (value == null || value < 0L) return "—"
        return when {
            value >= 100_000_000L -> String.format(Locale.US, "%.2f亿", value / 100_000_000.0)
            value >= 10_000L -> String.format(Locale.US, "%.1f万", value / 10_000.0)
            value >= 1_000L -> String.format(Locale.US, "%.1fK", value / 1_000.0)
            else -> value.toString()
        }
    }

    fun formatCompactBookmark(value: Double): String {
        if (value < 0.0 || value.isNaN() || value.isInfinite()) return "—"
        return when {
            value >= 1_000_000.0 -> String.format(Locale.US, "%.1fM", value / 1_000_000.0)
            value >= 1_000.0 -> String.format(Locale.US, "%.1fK", value / 1_000.0)
            else -> value.toLong().toString()
        }
    }

    /** 统计时间戳按 Unix 毫秒格式化；0、负值或缺失统一展示「未知」。 */
    fun formatStatsTimestamp(context: Context, epochMs: Long?): String {
        if (epochMs == null || epochMs <= 0L) {
            return context.getString(R.string.corpus_stats_time_unknown)
        }
        val rel = runCatching { DateParse.getTimeAgo(context, epochMs) }.getOrNull()
        val abs = DateUtils.formatDateTime(
            context,
            epochMs,
            DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH,
        )
        return if (!rel.isNullOrBlank()) "$rel · $abs" else abs
    }
}
