package ceui.pixiv.db.mirror

import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteQuery
import ceui.lisa.utils.Params
import java.util.Locale

/** 关注库检索范围（#1418）：综合 / 仅作品标签 / 画师名与个人简介。 */
enum class FollowingSearchScope {
    ALL,
    TAG,
    BIO,
}

/** 关注库画师作品属性多选 AND 筛选（#1418）：均基于本地镜像与被动缓存，零额外批量请求。 */
enum class FollowingArtistAttribute(internal val columnPredicate: String) {
    HAS_ILLUST("fp.hasIllust = 1"),
    HAS_MANGA("fp.hasManga = 1"),
    HAS_UGOIRA("fp.hasUgoira = 1"),
    HAS_NOVEL("fp.hasNovel = 1"),
    HAS_HAND_DRAWN("fp.hasHandDrawn = 1"),
    HAS_AI("fp.hasAi = 1"),
    HAS_SFW("fp.hasSfw = 1"),
    HAS_R18("fp.hasR18 = 1"),
    HAS_R18G("fp.hasR18G = 1"),
}

/**
 * 「花式筛选」的筛选条件。**纯数据、可 Parcelize 之外的一切都不掺**，界面把它当状态传，
 * [BookmarkMirrorQuery] 把它翻译成 SQL。
 *
 * 加一个筛选维度只需要：这里加一个字段 → [BookmarkMirrorQuery.appendWhere] 加一段条件 →
 * （若要走索引）在 [BookmarkMirrorEntity] 加列与索引。三处对齐，别处不动。
 */
data class BookmarkFilter(
    val shelfKey: String,
    /** 额外联合查询的书架键（关注库「全部」模式用于合并公开+悄悄关注，默认空 = 单架查询）。 */
    val extraShelfKeys: List<String> = emptyList(),

    /** 自由文本，支持布尔组合检索（空格隐式 AND / `OR` / `-排除` / `NOT` / 括号 / 引号）。 */
    val keyword: String = "",
    /** 关注库检索范围（综合 / 仅标签 / 仅画师名与简介）；非关注库忽略。 */
    val followingSearchScope: FollowingSearchScope = FollowingSearchScope.ALL,
    /** 关注库画师多维属性筛选（多选 AND：插画/漫画/动图/小说/手绘/AI/全年龄/R-18/R-18G）。 */
    val followingAttributes: Set<FollowingArtistAttribute> = emptySet(),

    /** 必须命中的标签（**小写归一**后的 tagName）。 */
    val tagNames: List<String> = emptyList(),
    /** true = 全部命中（AND），false = 命中任一（OR）。 */
    val tagMatchAll: Boolean = true,
    /** 必须不命中的标签（小写归一）。 */
    val excludedTagNames: List<String> = emptyList(),

    val authorIds: List<Long> = emptyList(),
    /** `illust` / `manga` / `ugoira` / `novel`，空 = 不限。 */
    val workTypes: List<String> = emptyList(),
    /** 见 `BookmarkMirrorMapper.ORIENTATION_*`，空 = 不限。 */
    val orientations: List<Int> = emptyList(),

    val ai: AiFilter = AiFilter.ANY,
    val age: AgeFilter = AgeFilter.ANY,
    val pages: PageFilter = PageFilter.ANY,
    val validity: ValidityFilter = ANY_VALIDITY,
    val download: DownloadFilter = DownloadFilter.ANY,

    val minBookmarks: Int? = null,
    val maxBookmarks: Int? = null,
    val minTextLength: Int? = null,
    val maxTextLength: Int? = null,
    /** 作品发布时间区间（epoch ms），闭区间；null = 不限。 */
    val createdFromMs: Long? = null,
    val createdToMs: Long? = null,
    /** 只看属于某个系列的作品。 */
    val seriesOnly: Boolean = false,

    val sort: BookmarkSort = BookmarkSort.BOOKMARK_NEWEST,
    /** [BookmarkSort.RANDOM] 的种子：同一个种子翻页顺序稳定，换一个就重新洗牌。 */
    val randomSeed: Long = 1L,
) {
    /** 参与本次查询的全部去重书架键（单架时长度恒为 1）。 */
    val allShelfKeys: List<String>
        get() = if (extraShelfKeys.isEmpty()) {
            listOf(shelfKey)
        } else {
            (listOf(shelfKey) + extraShelfKeys).filter { it.isNotBlank() }.distinct()
        }

    val isMultiShelf: Boolean
        get() = allShelfKeys.size > 1

    /** 除了书架本身，用户还额外加了条件吗（界面上「清空筛选」按钮的可用性）。 */
    val hasAnyCondition: Boolean
        get() = activeConditionCount > 0

    /**
     * 用户开了几个筛选**维度**（界面上「筛选 · N」那个数）。排序不算 —— 它不减少结果；
     * 同一维度里选了几项也只算一个（三个标签是一个「标签」条件）。
     */
    val activeConditionCount: Int
        get() = listOf(
            keyword.isNotBlank(),
            followingAttributes.isNotEmpty(),
            tagNames.isNotEmpty(),
            excludedTagNames.isNotEmpty(),
            authorIds.isNotEmpty(),
            workTypes.isNotEmpty(),
            orientations.isNotEmpty(),
            ai != AiFilter.ANY,
            age != AgeFilter.ANY,
            pages != PageFilter.ANY,
            validity != ANY_VALIDITY,
            download != DownloadFilter.ANY,
            minBookmarks != null || maxBookmarks != null,
            minTextLength != null || maxTextLength != null,
            createdFromMs != null || createdToMs != null,
            seriesOnly,
        ).count { it }

    companion object {
        val ANY_VALIDITY = ValidityFilter.ANY
    }
}

enum class AiFilter { ANY, ONLY_AI, EXCLUDE_AI }

enum class AgeFilter { ANY, ALL_AGES, R18, R18G }

enum class PageFilter { ANY, SINGLE_PAGE, MULTI_PAGE }

enum class ValidityFilter { ANY, VALID_ONLY, INVALID_ONLY }

enum class DownloadFilter { ANY, DOWNLOADED, PARTIAL, NOT_DOWNLOADED }

/**
 * 排序方式。[orderBy] 里的列名是**白名单常量**，永远不拼用户输入 —— 用户给的值一律走
 * `?` 绑定。
 *
 * [BOOKMARK_OLDEST] 就是这套系统存在的直接理由（友商 pixez #1323：收藏多了以后想看
 * 很久以前收藏的东西，只能一路滑）。服务端给不了倒序，本地表一句 `ASC` 就有了。
 */
enum class BookmarkSort(
    val orderBy: String,
    /**
     * 这个排序键在**单个书架内是否已经唯一**。唯一就不需要再补全序兜底键 —— 而少补一列，
     * `(shelfKey, <排序键>)` 索引就能独力满足整个 ORDER BY，SQLite 不再 `USE TEMP B-TREE`
     * （真机 1000 行实测：默认排序和倒序都从「索引扫描 + 临时排序」降成纯索引扫描）。
     * [BOOKMARK_NEWEST] / [BOOKMARK_OLDEST] 走的 `bookmarkSeq` 按构造就是书架内唯一的
     * （见 BookmarkMirrorEntity 的号段设计），其余排序键（发布时间、人气、页数、字数、标题）
     * 大量并列，必须补兜底键，否则 LIMIT/OFFSET 翻页会漏条目 / 出重复。
     */
    val uniqueKey: Boolean = false,
    /**
     * 排序键是宽高比时顺带要求 `aspectRatio > 0`。放进 WHERE 而不是 ORDER BY 表达式：
     * 范围条件和排序键是同一列，`(shelfKey, aspectRatio)` 索引一趟就把过滤和排序都做了。
     */
    val requiresKnownRatio: Boolean = false,
) {
    /** 收藏时间：新 → 旧（= pixiv 官方顺序）。 */
    BOOKMARK_NEWEST("bookmarkSeq DESC", uniqueKey = true),
    /** 收藏时间：旧 → 新。#1323。 */
    BOOKMARK_OLDEST("bookmarkSeq ASC", uniqueKey = true),
    CREATED_NEWEST("createDateMs DESC"),
    CREATED_OLDEST("createDateMs ASC"),
    /** 人气（总收藏数）。 */
    POPULAR_DESC("totalBookmarks DESC"),
    POPULAR_ASC("totalBookmarks ASC"),
    /** 浏览量。 */
    VIEWS_DESC("totalView DESC"),
    /** 页数（找「长漫画」用）。 */
    PAGES_DESC("pageCount DESC"),
    RATIO_TALLEST("aspectRatio ASC", requiresKnownRatio = true),
    RATIO_WIDEST("aspectRatio DESC", requiresKnownRatio = true),
    /** 字数（小说书架用）。 */
    LENGTH_DESC("textLength DESC"),
    LENGTH_ASC("textLength ASC"),
    TITLE_ASC("title ASC"),
    /** 随机漫游：种子在 SQL 里参与哈希，翻页稳定。 */
    RANDOM(""),
    ;

    val isRandom: Boolean get() = this == RANDOM
}

/**
 * [BookmarkFilter] → 可执行的 SQL。
 *
 * 全部走 [SimpleSQLiteQuery] + 位置参数：条件片段是代码里的常量字符串，用户输入
 * （关键词、标签名、作者 id、数值区间）一律 `?` 绑定，没有任何一处字符串拼接用户值。
 *
 * 四个出口共用同一段 WHERE：
 * - [rows]        列表本体（LIMIT/OFFSET 分页）
 * - [count]       命中总数（界面上的「共 N 件」）
 * - [tagFacets]   当前结果里的标签云（= 可以继续下钻的标签及其条数）
 * - [authorFacets] 当前结果里的作者云
 */
object BookmarkMirrorQuery {

    private const val ROWS = "bookmark_mirror_table"
    private const val TAGS = "bookmark_mirror_tag_table"
    private const val ARTIST_PROFILES = "following_artist_profile_table"
    private const val ARTIST_TAGS = "following_artist_tag_table"

    /** LIKE 的转义符。标题/标签里真出现 `%` `_` 的时候不该当通配符。 */
    private const val LIKE_ESCAPE = '\\'

    fun rows(filter: BookmarkFilter, limit: Int, offset: Int): SupportSQLiteQuery {
        val args = mutableListOf<Any?>()
        val where = buildWhere(filter, args)
        val sql = buildString {
            append("SELECT * FROM ").append(ROWS)
            append(" WHERE ").append(where)
            append(" ORDER BY ").append(orderClause(filter))
            append(" LIMIT ? OFFSET ?")
        }
        args += limit
        args += offset
        return SimpleSQLiteQuery(sql, args.toTypedArray())
    }

    fun count(filter: BookmarkFilter): SupportSQLiteQuery {
        val args = mutableListOf<Any?>()
        val where = buildWhere(filter, args)
        return SimpleSQLiteQuery("SELECT COUNT(*) FROM $ROWS WHERE $where", args.toTypedArray())
    }

    /**
     * 按当前筛选与排序读出全部命中的 targetId，用于批量清理：
     * 不捞 [BookmarkMirrorEntity.payloadJson]，几千行也只需几毫秒，且顺序与屏幕列表完全一致。
     */
    fun targetIds(filter: BookmarkFilter): SupportSQLiteQuery {
        val args = mutableListOf<Any?>()
        val where = buildWhere(filter, args)
        val sql = "SELECT targetId FROM $ROWS WHERE $where ORDER BY ${orderClause(filter)}"
        return SimpleSQLiteQuery(sql, args.toTypedArray())
    }

    /**
     * 当前筛选结果里的标签频次表。
     *
     * 关注书架同时融合本地被动沉淀的全量画师标签表与镜像预览标签表（按 targetId + tagName 去重），
     * 收藏书架保持原有单表索引路径不变。
     */
    fun tagFacets(filter: BookmarkFilter, limit: Int): SupportSQLiteQuery {
        val parsedShelf = BookmarkShelf.parse(filter.shelfKey)
        val isUserShelf = parsedShelf?.contentType == MirrorContentType.USER
        val ownerUid = parsedShelf?.ownerUid ?: 0L
        val args = mutableListOf<Any?>()
        if (isUserShelf && ownerUid > 0L) {
            val shelfKeys = filter.allShelfKeys
            val shelfIn = shelfKeys.joinToString(",") { "?" }
            args += ownerUid
            args.addAll(shelfKeys)
            val where = buildWhere(filter, args)
            val sql = "SELECT u.tagName AS tagName, MAX(u.displayName) AS displayName, " +
                "MAX(u.translatedName) AS translatedName, COUNT(DISTINCT u.targetId) AS hitCount " +
                "FROM (" +
                "SELECT artistId AS targetId, tagName, displayName, translatedName FROM $ARTIST_TAGS WHERE ownerUid = ? " +
                "UNION " +
                "SELECT targetId, tagName, displayName, translatedName FROM $TAGS WHERE shelfKey IN ($shelfIn)" +
                ") u WHERE u.targetId IN (SELECT targetId FROM $ROWS WHERE $where) " +
                "GROUP BY u.tagName ORDER BY hitCount DESC, u.tagName ASC LIMIT ?"
            args += limit
            return SimpleSQLiteQuery(sql, args.toTypedArray())
        }

        val shelfKeys = filter.allShelfKeys
        if (shelfKeys.size == 1) {
            args += shelfKeys.first()
            val where = buildWhere(filter, args)
            val sql = "SELECT t.tagName AS tagName, MAX(t.displayName) AS displayName, " +
                "MAX(t.translatedName) AS translatedName, COUNT(*) AS hitCount " +
                "FROM $TAGS t WHERE t.shelfKey = ? AND t.targetId IN " +
                "(SELECT targetId FROM $ROWS WHERE $where) " +
                "GROUP BY t.tagName ORDER BY hitCount DESC, t.tagName ASC LIMIT ?"
            args += limit
            return SimpleSQLiteQuery(sql, args.toTypedArray())
        }
        val shelfIn = shelfKeys.joinToString(",") { "?" }
        args.addAll(shelfKeys)
        val where = buildWhere(filter, args)
        val sql = "SELECT t.tagName AS tagName, MAX(t.displayName) AS displayName, " +
            "MAX(t.translatedName) AS translatedName, COUNT(DISTINCT t.targetId) AS hitCount " +
            "FROM $TAGS t WHERE t.shelfKey IN ($shelfIn) AND t.targetId IN " +
            "(SELECT targetId FROM $ROWS WHERE $where) " +
            "GROUP BY t.tagName ORDER BY hitCount DESC, t.tagName ASC LIMIT ?"
        args += limit
        return SimpleSQLiteQuery(sql, args.toTypedArray())
    }

    fun authorFacets(filter: BookmarkFilter, limit: Int): SupportSQLiteQuery {
        val args = mutableListOf<Any?>()
        val where = buildWhere(filter, args)
        val sql = "SELECT authorId AS authorId, MAX(authorName) AS authorName, COUNT(*) AS hitCount " +
            "FROM $ROWS WHERE $where AND authorId > 0 AND authorName != '' " +
            "GROUP BY authorId ORDER BY hitCount DESC, authorName ASC LIMIT ?"
        args += limit
        return SimpleSQLiteQuery(sql, args.toTypedArray())
    }

    /** 读取当前筛选（除下载条件外）命中的指定 [targetIds] 行，用于精确判断是否跨越下载筛选边界。 */
    fun matchingTargets(filter: BookmarkFilter, targetIds: Collection<Long>): SupportSQLiteQuery {
        val args = mutableListOf<Any?>()
        val baseWhere = buildWhere(filter.copy(download = DownloadFilter.ANY), args)
        val idIn = targetIds.joinToString(",") { "?" }
        args.addAll(targetIds)
        val sql = "SELECT targetId, pageCount FROM $ROWS WHERE ($baseWhere) AND targetId IN ($idIn)"
        return SimpleSQLiteQuery(sql, args.toTypedArray())
    }

    // ───────────────────────────── 内部 ─────────────────────────────

    private fun orderClause(filter: BookmarkFilter): String {
        val primary = if (filter.sort.isRandom) {
            "(targetId * 2654435761 + ${filter.randomSeed}) % 1000000007"
        } else {
            filter.sort.orderBy
        }
        // 多书架联合查询时，各书架的 bookmarkSeq 独立编号，不再全局唯一，必须补 targetId 兜底键。
        val isUnique = filter.sort.uniqueKey && !filter.isMultiShelf
        return if (isUnique) primary else "$primary, targetId DESC"
    }

    /** 拼 WHERE，同时把绑定值按出现顺序追加进 [args]。 */
    private fun buildWhere(filter: BookmarkFilter, args: MutableList<Any?>): String {
        val clauses = mutableListOf<String>()
        val shelfKeys = filter.allShelfKeys
        if (shelfKeys.size == 1) {
            clauses += "shelfKey = ?"
            args += shelfKeys.first()
        } else {
            clauses += "shelfKey IN (${shelfKeys.joinToString(",") { "?" }})"
            args.addAll(shelfKeys)
        }

        val parsedShelf = BookmarkShelf.parse(filter.shelfKey)
        val isUserShelf = parsedShelf?.contentType == MirrorContentType.USER
        val ownerUid = parsedShelf?.ownerUid ?: 0L

        appendKeyword(filter, isUserShelf, ownerUid, shelfKeys, clauses, args)
        appendFollowingAttributes(filter, isUserShelf, ownerUid, clauses, args)
        appendTags(filter, isUserShelf, ownerUid, shelfKeys, clauses, args)
        appendInList(clauses, args, "authorId", filter.authorIds)
        appendInList(clauses, args, "workType", filter.workTypes)
        appendInList(clauses, args, "orientation", filter.orientations)

        when (filter.ai) {
            AiFilter.ANY -> Unit
            AiFilter.ONLY_AI -> clauses += "aiType = 2"
            AiFilter.EXCLUDE_AI -> clauses += "aiType != 2"
        }

        when (filter.age) {
            AgeFilter.ANY -> Unit
            AgeFilter.ALL_AGES -> clauses += "xRestrict = 0"
            AgeFilter.R18 -> clauses += "xRestrict = 1"
            AgeFilter.R18G -> clauses += "xRestrict = 2"
        }

        when (filter.pages) {
            PageFilter.ANY -> Unit
            PageFilter.SINGLE_PAGE -> clauses += "pageCount <= 1"
            PageFilter.MULTI_PAGE -> clauses += "pageCount > 1"
        }

        when (filter.validity) {
            ValidityFilter.ANY -> Unit
            ValidityFilter.VALID_ONLY -> clauses += "isVisible = 1"
            ValidityFilter.INVALID_ONLY -> clauses += "isVisible = 0"
        }

        appendDownloadFilter(filter.download, clauses, args)

        appendRange(clauses, args, "totalBookmarks", filter.minBookmarks, filter.maxBookmarks)
        appendRange(clauses, args, "textLength", filter.minTextLength, filter.maxTextLength)
        if (filter.createdFromMs != null || filter.createdToMs != null) {
            clauses += "createDateMs > 0"
        }
        appendRange(clauses, args, "createDateMs", filter.createdFromMs, filter.createdToMs)

        if (filter.seriesOnly) clauses += "seriesId > 0"
        if (filter.sort.requiresKnownRatio) clauses += "aspectRatio > 0"

        return clauses.joinToString(" AND ")
    }

    private fun appendDownloadFilter(
        download: DownloadFilter,
        clauses: MutableList<String>,
        args: MutableList<Any?>,
    ) {
        when (download) {
            DownloadFilter.ANY -> Unit
            DownloadFilter.DOWNLOADED -> {
                // 单页/动图需存在 page = 0 或 page < 0 的非小说记录（排除仅有越界页码的异常导入）；
                // 多 P 作品必须 0..pageCount-1 全部齐全，仅有 page < 0 旧记录不视作全 P 已下完。
                clauses += """
                    (
                      CASE
                        WHEN pageCount <= 1 THEN EXISTS (
                          SELECT 1 FROM illust_download_table d
                          WHERE d.illustId = $ROWS.targetId AND instr(d.fileName, ?) = 0
                            AND (d.page = 0 OR d.page < 0)
                        )
                        ELSE (
                          SELECT COUNT(DISTINCT CASE WHEN d.page >= 0 AND d.page < $ROWS.pageCount THEN d.page END)
                          FROM illust_download_table d
                          WHERE d.illustId = $ROWS.targetId AND instr(d.fileName, ?) = 0
                        ) >= $ROWS.pageCount
                      END
                    )
                """.trimIndent()
                repeat(2) { args += Params.NOVEL_KEY }
            }
            DownloadFilter.PARTIAL -> {
                // 仅多 P 作品存在「部分下载」：有效页数在 1..pageCount-1，或仅有 page < 0 存量行。
                clauses += """
                    (
                      pageCount > 1 AND (
                        (
                          (SELECT COUNT(DISTINCT CASE WHEN d.page >= 0 AND d.page < $ROWS.pageCount THEN d.page END)
                           FROM illust_download_table d
                           WHERE d.illustId = $ROWS.targetId AND instr(d.fileName, ?) = 0)
                          BETWEEN 1 AND ($ROWS.pageCount - 1)
                        )
                        OR (
                          (SELECT COUNT(DISTINCT CASE WHEN d.page >= 0 AND d.page < $ROWS.pageCount THEN d.page END)
                           FROM illust_download_table d
                           WHERE d.illustId = $ROWS.targetId AND instr(d.fileName, ?) = 0) = 0
                          AND EXISTS (
                            SELECT 1 FROM illust_download_table d
                            WHERE d.illustId = $ROWS.targetId AND instr(d.fileName, ?) = 0 AND d.page < 0
                          )
                        )
                      )
                    )
                """.trimIndent()
                repeat(3) { args += Params.NOVEL_KEY }
            }
            DownloadFilter.NOT_DOWNLOADED -> {
                // 与角标中枢同口径：不存在有效范围内的下载记录（仅有越界页码也视为未下载）。
                clauses += """
                    NOT EXISTS (
                      SELECT 1 FROM illust_download_table d
                      WHERE d.illustId = $ROWS.targetId AND instr(d.fileName, ?) = 0
                        AND (d.page < 0 OR (d.page >= 0 AND d.page < MAX(1, $ROWS.pageCount)))
                    )
                """.trimIndent()
                args += Params.NOVEL_KEY
            }
        }
    }

    /**
     * 关键词检索：统一经 [BooleanQueryParser] 解析为布尔表达式（支持 AND / OR / -NOT / 括号 / 引号）。
     * 语法不完整（如括号未闭合）时退回安全字面分词 AND，避免打字中途直接报错或 SQL 异常。
     */
    private fun appendKeyword(
        filter: BookmarkFilter,
        isUserShelf: Boolean,
        ownerUid: Long,
        shelfKeys: List<String>,
        clauses: MutableList<String>,
        args: MutableList<Any?>,
    ) {
        if (filter.keyword.isBlank()) return
        val compileTerm: (String, MutableList<Any?>) -> String = if (isUserShelf) {
            { term, outArgs -> compileFollowingTerm(term, filter.followingSearchScope, ownerUid, shelfKeys, outArgs) }
        } else {
            ::compileWorkTerm
        }
        when (val parsed = BooleanQueryParser.parse(filter.keyword)) {
            BooleanQueryResult.Empty -> Unit
            is BooleanQueryResult.Parsed -> {
                clauses += parsed.expr.toSql(args, compileTerm)
            }
            is BooleanQueryResult.Invalid -> {
                val fallbackTerms = filter.keyword.trim().lowercase(Locale.ROOT)
                    .split(WHITESPACE)
                    .filter { it.isNotEmpty() }
                    .distinct()
                    .take(MAX_KEYWORD_TERMS)
                fallbackTerms.forEach { term ->
                    clauses += compileTerm(term, args)
                }
            }
        }
    }

    private fun compileWorkTerm(term: String, args: MutableList<Any?>): String {
        val asId = term.toLongOrNull()?.takeIf { it > 0L }
        return if (asId != null) {
            args += "%${escapeLike(term)}%"
            args += asId
            args += asId
            "(searchText LIKE ? ESCAPE '$LIKE_ESCAPE' OR targetId = ? OR authorId = ?)"
        } else {
            args += "%${escapeLike(term)}%"
            "searchText LIKE ? ESCAPE '$LIKE_ESCAPE'"
        }
    }

    private fun compileFollowingTerm(
        term: String,
        scope: FollowingSearchScope,
        ownerUid: Long,
        shelfKeys: List<String>,
        args: MutableList<Any?>,
    ): String {
        val like = "%${escapeLike(term)}%"
        val asId = term.toLongOrNull()?.takeIf { it > 0L }
        val shelfIn = shelfKeys.joinToString(",") { "?" }
        return when (scope) {
            FollowingSearchScope.TAG -> {
                val parts = mutableListOf<String>()
                if (ownerUid > 0L) {
                    parts += "EXISTS (SELECT 1 FROM $ARTIST_TAGS ft WHERE ft.ownerUid = ? " +
                        "AND ft.artistId = $ROWS.targetId AND ft.searchText LIKE ? ESCAPE '$LIKE_ESCAPE')"
                    args += ownerUid
                    args += like
                }
                parts += "EXISTS (SELECT 1 FROM $TAGS bt WHERE bt.shelfKey IN ($shelfIn) " +
                    "AND bt.targetId = $ROWS.targetId AND (LOWER(bt.displayName) LIKE ? ESCAPE '$LIKE_ESCAPE' " +
                    "OR LOWER(bt.translatedName) LIKE ? ESCAPE '$LIKE_ESCAPE'))"
                args.addAll(shelfKeys)
                args += like
                args += like
                "(${parts.joinToString(" OR ")})"
            }
            FollowingSearchScope.BIO -> {
                val parts = mutableListOf<String>()
                parts += "LOWER($ROWS.authorName) LIKE ? ESCAPE '$LIKE_ESCAPE'"
                args += like
                if (ownerUid > 0L) {
                    parts += "EXISTS (SELECT 1 FROM $ARTIST_PROFILES fp WHERE fp.ownerUid = ? " +
                        "AND fp.artistId = $ROWS.targetId AND fp.bioSearchText LIKE ? ESCAPE '$LIKE_ESCAPE')"
                    args += ownerUid
                    args += like
                }
                if (asId != null) {
                    parts += "$ROWS.targetId = ?"
                    args += asId
                }
                "(${parts.joinToString(" OR ")})"
            }
            FollowingSearchScope.ALL -> {
                val parts = mutableListOf<String>()
                parts += "$ROWS.searchText LIKE ? ESCAPE '$LIKE_ESCAPE'"
                args += like
                if (asId != null) {
                    parts += "$ROWS.targetId = ?"
                    args += asId
                }
                if (ownerUid > 0L) {
                    parts += "EXISTS (SELECT 1 FROM $ARTIST_PROFILES fp WHERE fp.ownerUid = ? " +
                        "AND fp.artistId = $ROWS.targetId AND fp.bioSearchText LIKE ? ESCAPE '$LIKE_ESCAPE')"
                    args += ownerUid
                    args += like
                    parts += "EXISTS (SELECT 1 FROM $ARTIST_TAGS ft WHERE ft.ownerUid = ? " +
                        "AND ft.artistId = $ROWS.targetId AND ft.searchText LIKE ? ESCAPE '$LIKE_ESCAPE')"
                    args += ownerUid
                    args += like
                }
                "(${parts.joinToString(" OR ")})"
            }
        }
    }

    private fun appendFollowingAttributes(
        filter: BookmarkFilter,
        isUserShelf: Boolean,
        ownerUid: Long,
        clauses: MutableList<String>,
        args: MutableList<Any?>,
    ) {
        if (!isUserShelf || filter.followingAttributes.isEmpty() || ownerUid <= 0L) return
        val predicates = FollowingArtistAttribute.entries
            .filter { it in filter.followingAttributes }
            .joinToString(" AND ") { it.columnPredicate }
        clauses += "EXISTS (SELECT 1 FROM $ARTIST_PROFILES fp WHERE fp.ownerUid = ? " +
            "AND fp.artistId = $ROWS.targetId AND $predicates)"
        args += ownerUid
    }

    private fun appendTags(
        filter: BookmarkFilter,
        isUserShelf: Boolean,
        ownerUid: Long,
        shelfKeys: List<String>,
        clauses: MutableList<String>,
        args: MutableList<Any?>,
    ) {
        val include = filter.tagNames.filter { it.isNotBlank() }.distinct()
        if (include.isNotEmpty()) {
            val placeholders = include.joinToString(",") { "?" }
            if (isUserShelf && ownerUid > 0L) {
                val shelfIn = shelfKeys.joinToString(",") { "?" }
                val unionSubquery = "SELECT artistId AS targetId, tagName FROM $ARTIST_TAGS " +
                    "WHERE ownerUid = ? AND tagName IN ($placeholders) " +
                    "UNION " +
                    "SELECT targetId, tagName FROM $TAGS WHERE shelfKey IN ($shelfIn) AND tagName IN ($placeholders)"
                if (filter.tagMatchAll) {
                    clauses += "targetId IN (SELECT targetId FROM ($unionSubquery) GROUP BY targetId HAVING COUNT(DISTINCT tagName) = ?)"
                    args += ownerUid
                    args.addAll(include)
                    args.addAll(shelfKeys)
                    args.addAll(include)
                    args += include.size
                } else {
                    clauses += "targetId IN (SELECT targetId FROM ($unionSubquery))"
                    args += ownerUid
                    args.addAll(include)
                    args.addAll(shelfKeys)
                    args.addAll(include)
                }
            } else if (shelfKeys.size == 1) {
                if (filter.tagMatchAll) {
                    clauses += "targetId IN (SELECT targetId FROM $TAGS WHERE shelfKey = ? AND tagName IN ($placeholders) " +
                        "GROUP BY targetId HAVING COUNT(DISTINCT tagName) = ?)"
                    args += shelfKeys.first()
                    args.addAll(include)
                    args += include.size
                } else {
                    clauses += "targetId IN (SELECT targetId FROM $TAGS WHERE shelfKey = ? AND tagName IN ($placeholders))"
                    args += shelfKeys.first()
                    args.addAll(include)
                }
            } else {
                val shelfIn = shelfKeys.joinToString(",") { "?" }
                if (filter.tagMatchAll) {
                    clauses += "targetId IN (SELECT targetId FROM $TAGS WHERE shelfKey IN ($shelfIn) AND tagName IN ($placeholders) " +
                        "GROUP BY targetId HAVING COUNT(DISTINCT tagName) = ?)"
                    args.addAll(shelfKeys)
                    args.addAll(include)
                    args += include.size
                } else {
                    clauses += "targetId IN (SELECT targetId FROM $TAGS WHERE shelfKey IN ($shelfIn) AND tagName IN ($placeholders))"
                    args.addAll(shelfKeys)
                    args.addAll(include)
                }
            }
        }
        val exclude = filter.excludedTagNames.filter { it.isNotBlank() }.distinct()
        if (exclude.isNotEmpty()) {
            val placeholders = exclude.joinToString(",") { "?" }
            if (isUserShelf && ownerUid > 0L) {
                val shelfIn = shelfKeys.joinToString(",") { "?" }
                clauses += "targetId NOT IN (" +
                    "SELECT artistId FROM $ARTIST_TAGS WHERE ownerUid = ? AND tagName IN ($placeholders) " +
                    "UNION " +
                    "SELECT targetId FROM $TAGS WHERE shelfKey IN ($shelfIn) AND tagName IN ($placeholders)" +
                    ")"
                args += ownerUid
                args.addAll(exclude)
                args.addAll(shelfKeys)
                args.addAll(exclude)
            } else if (shelfKeys.size == 1) {
                clauses += "targetId NOT IN (SELECT targetId FROM $TAGS WHERE shelfKey = ? AND tagName IN ($placeholders))"
                args += shelfKeys.first()
                args.addAll(exclude)
            } else {
                val shelfIn = shelfKeys.joinToString(",") { "?" }
                clauses += "targetId NOT IN (SELECT targetId FROM $TAGS WHERE shelfKey IN ($shelfIn) AND tagName IN ($placeholders))"
                args.addAll(shelfKeys)
                args.addAll(exclude)
            }
        }
    }

    private fun appendInList(clauses: MutableList<String>, args: MutableList<Any?>, column: String, values: List<Any>) {
        if (values.isEmpty()) return
        val distinct = values.distinct()
        clauses += "$column IN (${distinct.joinToString(",") { "?" }})"
        args.addAll(distinct)
    }

    private fun appendRange(
        clauses: MutableList<String>,
        args: MutableList<Any?>,
        column: String,
        min: Number?,
        max: Number?,
    ) {
        if (min != null) {
            clauses += "$column >= ?"
            args += min
        }
        if (max != null) {
            clauses += "$column <= ?"
            args += max
        }
    }

    private fun escapeLike(raw: String): String = buildString(raw.length + 4) {
        raw.forEach { ch ->
            if (ch == '%' || ch == '_' || ch == LIKE_ESCAPE) append(LIKE_ESCAPE)
            append(ch)
        }
    }

    private val WHITESPACE = Regex("\\s+")

    /** 退回分词模式时的词数上限。 */
    private const val MAX_KEYWORD_TERMS = 8
}
