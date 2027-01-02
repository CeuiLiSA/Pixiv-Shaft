package ceui.pixiv.db.mirror

import ceui.lisa.activities.Shaft
import ceui.loxia.Novel
import ceui.loxia.Tag
import ceui.pixiv.api.model.Illust
import ceui.pixiv.api.model.UserPreview
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import timber.log.Timber
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 网络模型（[Illust] / [Novel] / [UserPreview]）→ 镜像行 + 标签行。
 *
 * 这里是**唯一**决定「哪些字段被摊平成可筛选列」的地方。加一个筛选维度 = 在
 * [BookmarkMirrorEntity] 加一列 + 在这里填上 + 在 [BookmarkMirrorQuery] 加一个条件，
 * 三处对齐，别处不用动。
 *
 * 纯函数、无 Android 依赖（除了 [Shaft.sGson] 这一处序列化），可以单测。
 */
object BookmarkMirrorMapper {

    private const val TAG = "BookmarkMirror/Map"

    /** 画幅取向。方图的判定给 5% 容差，不然几乎没有作品算「方」。 */
    private const val SQUARE_TOLERANCE = 0.05f

    fun fromIllust(
        shelf: BookmarkShelf,
        illust: Illust,
        bookmarkSeq: Long,
        generation: Int,
        now: Long,
    ): MirrorRow {
        val tags = illust.tags.orEmpty()
        val tagRows = tagRows(shelf, illust.id, tags)
        val authorName = illust.user?.name.orEmpty()
        val title = illust.title.orEmpty()
        val width = illust.width
        val height = illust.height
        return MirrorRow(
            row = BookmarkMirrorEntity(
                shelfKey = shelf.key,
                targetId = illust.id,
                ownerUid = shelf.ownerUid,
                contentType = shelf.contentType.code,
                restrictCode = shelf.restrict.code,
                bookmarkSeq = bookmarkSeq,
                payloadJson = Shaft.sGson.toJson(illust),
                previewUrl = illust.image_urls?.let { it.medium ?: it.square_medium }.orEmpty(),
                title = title,
                authorId = illust.user?.id ?: 0L,
                authorName = authorName,
                workType = illust.type ?: "illust",
                pageCount = illust.page_count,
                width = width,
                height = height,
                aspectRatio = aspectRatioOf(width, height),
                orientation = orientationOf(width, height),
                totalBookmarks = illust.total_bookmarks ?: 0,
                totalView = illust.total_view ?: 0,
                textLength = 0,
                createDateMs = parseCreateDate(illust.create_date),
                aiType = illust.illust_ai_type,
                xRestrict = illust.x_restrict ?: 0,
                sanityLevel = illust.sanity_level ?: 0,
                // 失效作品（非公开 / 限定 / 无法显示，见 Illust.isUnavailable）服务端回
                // visible=false，其余字段随失效原因而变（多数近乎为空，商店政策藏起来的仍带占位图）。
                // 照样入库（用户自己收藏过的东西不该凭空消失），由界面上的「失效作品」筛选决定看不看。
                // 注意这一列的口径是 `!= false`（null 当可见），与 feeds 侧 `isUnavailable`
                // 的 `!= true` 不同：这里要落库、要能用 SQL 反查「只看失效的」，
                // 而 feeds 侧面对的是「服务端没说能看」就当不能看。
                isVisible = illust.visible != false,
                isMuted = illust.is_muted == true,
                seriesId = illust.series?.id ?: 0L,
                // 用**真正入库的**行数，不是 tags.size：重名标签（pixiv 偶发下发）
                // 在 tagRows 里被去重了，用原始条数会和标签表对不上（真机上有 5 行不符）。
                tagCount = tagRows.size,
                searchText = buildSearchText(title, authorName, tags),
                syncedAt = now,
                generation = generation,
            ),
            tags = tagRows,
        )
    }

    fun fromNovel(
        shelf: BookmarkShelf,
        novel: Novel,
        bookmarkSeq: Long,
        generation: Int,
        now: Long,
    ): MirrorRow {
        val tags = novel.tags.orEmpty()
        val tagRows = tagRows(shelf, novel.id, tags)
        val authorName = novel.user?.name.orEmpty()
        val title = novel.title.orEmpty()
        return MirrorRow(
            row = BookmarkMirrorEntity(
                shelfKey = shelf.key,
                targetId = novel.id,
                ownerUid = shelf.ownerUid,
                contentType = shelf.contentType.code,
                restrictCode = shelf.restrict.code,
                bookmarkSeq = bookmarkSeq,
                payloadJson = Shaft.sGson.toJson(novel),
                previewUrl = novel.image_urls?.let { it.medium ?: it.square_medium }.orEmpty(),
                title = title,
                authorId = novel.user?.id ?: 0L,
                authorName = authorName,
                workType = "novel",
                pageCount = novel.page_count ?: 1,
                width = 0,
                height = 0,
                aspectRatio = 0f,
                orientation = ORIENTATION_UNKNOWN,
                totalBookmarks = novel.total_bookmarks ?: 0,
                totalView = novel.total_view ?: 0,
                textLength = novel.text_length ?: 0,
                createDateMs = parseCreateDate(novel.create_date),
                aiType = novel.novel_ai_type,
                xRestrict = novel.x_restrict ?: 0,
                sanityLevel = 0,
                isVisible = novel.visible != false,
                isMuted = novel.is_muted == true,
                seriesId = novel.series?.id ?: 0L,
                // 用**真正入库的**行数，不是 tags.size：重名标签（pixiv 偶发下发）
                // 在 tagRows 里被去重了，用原始条数会和标签表对不上（真机上有 5 行不符）。
                tagCount = tagRows.size,
                searchText = buildSearchText(title, authorName, tags),
                syncedAt = now,
                generation = generation,
            ),
            tags = tagRows,
        )
    }

    /**
     * 一位关注的用户。作品维度的列（页数、画幅、人气、分级…）对人没有意义，一律填「未知」，
     * 筛选面板也不会给用户书架露出那些节；借用的只有四处，都是有真实语义的：
     *
     * - [BookmarkMirrorEntity.createDateMs] = 预览作品里**最新一件的发布时间**，即「最近投稿」。
     *   `/v1/user/following` 附带的预览就是对方最近的作品，于是「发布时间」排序在这个书架上
     *   就是「最近有更新 / 最久没更新」—— 清理多年不更新的关注，正是这份镜像能给的东西。
     * - [BookmarkMirrorEntity.isVisible] = 预览中是否存在可见作品（插画或小说）。预览作品全空
     *   时记为 `false`（对应「已失效关注」筛选：删光作品 / 被隐藏 / 空号）。本地刚点击关注时
     *   尚无预览（[previewLoaded] = false），暂记为 `true`，待增量同步拉回真实预览后更新。
     * - 标签表 = 预览作品的标签并集，回答「我关注的人最近在画什么」。只覆盖最近几件，
     *   面板上会写明这一点，不冒充画师的全部标签。
     * - [BookmarkMirrorEntity.authorId] = 用户自己，纯数字关键词按 uid 命中不用另写分支。
     */
    fun fromUserPreview(
        shelf: BookmarkShelf,
        preview: UserPreview,
        bookmarkSeq: Long,
        generation: Int,
        now: Long,
        previewLoaded: Boolean = true,
    ): MirrorRow {
        val user = requireNotNull(preview.user) { "关注预览缺少 user" }
        val visibleIllusts = preview.illusts.filter { it.visible != false }
        val visibleNovels = preview.novels.orEmpty().filter { it.visible != false }
        val works = visibleIllusts.map { it.tags.orEmpty() to it.create_date } +
            visibleNovels.map { it.tags.orEmpty() to it.create_date }
        val tags = works.flatMap { it.first }
        val tagRows = tagRows(shelf, user.id, tags)
        val name = user.name.orEmpty()
        return MirrorRow(
            row = BookmarkMirrorEntity(
                shelfKey = shelf.key,
                targetId = user.id,
                ownerUid = shelf.ownerUid,
                contentType = shelf.contentType.code,
                restrictCode = shelf.restrict.code,
                bookmarkSeq = bookmarkSeq,
                payloadJson = Shaft.sGson.toJson(preview),
                title = name,
                authorId = user.id,
                authorName = name,
                workType = WORK_TYPE_USER,
                pageCount = 0,
                width = 0,
                height = 0,
                aspectRatio = 0f,
                orientation = ORIENTATION_UNKNOWN,
                totalBookmarks = 0,
                totalView = 0,
                textLength = 0,
                createDateMs = works.maxOfOrNull { parseCreateDate(it.second) } ?: 0L,
                aiType = 0,
                xRestrict = 0,
                sanityLevel = 0,
                isVisible = !previewLoaded || works.isNotEmpty(),
                isMuted = preview.is_muted == true,
                seriesId = 0L,
                tagCount = tagRows.size,
                // 作者名那一格放 pixiv 账号（@xxx）：用户记得住的往往是账号而不是昵称
                searchText = buildSearchText(name, user.account.orEmpty(), tags),
                syncedAt = now,
                generation = generation,
            ),
            tags = tagRows,
        )
    }

    /**
     * 供数据库迁移（v45 → v46）回填存量关注行的 [BookmarkMirrorEntity.isVisible]：
     * 直接按 JSON 树检查 `illusts` / `novels` 是否存在可见预览作品（`visible != false`），
     * 不依赖 [Shaft.sGson]（迁移可能早于其初始化）；损坏 JSON 按可见放行，避免误判或中断开库。
     */
    @JvmStatic
    fun hasVisiblePreviewWorks(payloadJson: String): Boolean = try {
        val root = JsonParser.parseString(payloadJson)
        if (!root.isJsonObject) {
            true
        } else {
            val obj = root.asJsonObject
            hasVisibleWorkArray(obj.get("illusts")) || hasVisibleWorkArray(obj.get("novels"))
        }
    } catch (_: Throwable) {
        true
    }

    private fun hasVisibleWorkArray(element: JsonElement?): Boolean {
        if (element == null || !element.isJsonArray) return false
        for (item in element.asJsonArray) {
            if (!item.isJsonObject) continue
            val visible = item.asJsonObject.get("visible")
            val isHidden = visible != null && visible.isJsonPrimitive &&
                visible.asJsonPrimitive.isBoolean && !visible.asBoolean
            if (!isHidden) return true
        }
        return false
    }

    private fun tagRows(shelf: BookmarkShelf, targetId: Long, tags: List<Tag>): List<BookmarkMirrorTagEntity> {
        if (tags.isEmpty()) return emptyList()
        // distinctBy：主键含 tagName，同一作品重名标签（pixiv 偶发）会在一次 insert 里
        // 撞主键。REPLACE 能兜住，但白白多一次删+插，不如在内存里先去掉。
        return tags.asSequence()
            .mapNotNull { tag ->
                val display = tag.name?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                BookmarkMirrorTagEntity(
                    shelfKey = shelf.key,
                    targetId = targetId,
                    tagName = display.lowercase(Locale.ROOT),
                    displayName = display,
                    translatedName = tag.translated_name.orEmpty(),
                )
            }
            .distinctBy { it.tagName }
            .toList()
    }

    /**
     * 检索列：标题 + 作者 + 标签原名 + 标签译名，全部小写、空格分隔。
     *
     * 译名一起进去，是为了让中文用户搜「原创」也能命中 `オリジナル`。
     */
    private fun buildSearchText(title: String, authorName: String, tags: List<Tag>): String {
        val builder = StringBuilder(title.length + authorName.length + tags.size * 12)
        builder.append(title).append(' ').append(authorName)
        tags.forEach { tag ->
            tag.name?.let { builder.append(' ').append(it) }
            tag.translated_name?.let { builder.append(' ').append(it) }
        }
        return builder.toString().lowercase(Locale.ROOT)
    }

    private fun aspectRatioOf(width: Int, height: Int): Float =
        if (width > 0 && height > 0) width.toFloat() / height.toFloat() else 0f

    private fun orientationOf(width: Int, height: Int): Int {
        if (width <= 0 || height <= 0) return ORIENTATION_UNKNOWN
        val ratio = width.toFloat() / height.toFloat()
        return when {
            ratio > 1f + SQUARE_TOLERANCE -> ORIENTATION_LANDSCAPE
            ratio < 1f - SQUARE_TOLERANCE -> ORIENTATION_PORTRAIT
            else -> ORIENTATION_SQUARE
        }
    }

    /**
     * `2023-06-14T21:03:11+09:00` → epoch ms。解析不了给 0（= 未知，年份筛选自然落空）。
     *
     * 不复用 `DateParse`：那边是给界面拼展示串的，容错策略是「拿不到就编一个假日期」，
     * 落进可筛选列会变成一堆假的 2022-03-21。
     */
    fun parseCreateDate(raw: String?): Long {
        if (raw.isNullOrEmpty()) return 0L
        return try {
            ZonedDateTime.parse(raw, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant().toEpochMilli()
        } catch (t: Throwable) {
            Timber.tag(TAG).v("create_date 解析失败，按未知处理: %s", raw)
            0L
        }
    }

    /** 关注书架的 [BookmarkMirrorEntity.workType]。 */
    const val WORK_TYPE_USER = "user"

    const val ORIENTATION_UNKNOWN = 0
    const val ORIENTATION_LANDSCAPE = 1
    const val ORIENTATION_PORTRAIT = 2
    const val ORIENTATION_SQUARE = 3
}

/** 一条作品映射出来的全部行：主表一行 + 标签表 N 行。 */
data class MirrorRow(
    val row: BookmarkMirrorEntity,
    val tags: List<BookmarkMirrorTagEntity>,
)
