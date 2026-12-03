package ceui.pixiv.db.mirror

import ceui.loxia.Tag
import ceui.loxia.User
import ceui.pixiv.api.model.UserPreview
import ceui.pixiv.api.model.UserWorkTag
import ceui.pixiv.api.model.WebUserDetail
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.Locale

/**
 * 将已关注画师的本地数据（镜像预览 `UserPreview`、已浏览主页 `UserDetailResponse`/`WebUserDetail`、
 * 已打开的高级标签 `UserWorkTag`）归一化为 [FollowingArtistProfileEntity] 与 [FollowingArtistTagEntity]。
 *
 * 合并规则始终「只升不降」：预览刷新绝不覆盖从主页拿到的完整简介或精确作品数；
 * 仅来自预览作品的标签（`workCount == 0`）不覆盖已有的精确标签计数（`workCount > 0`）。
 */
object FollowingArtistProfileMapper {

    fun buildBioSearchText(name: String, account: String, comment: String): String =
        buildString(name.length + account.length + comment.length + 2) {
            append(name)
            if (account.isNotEmpty()) append(' ').append(account)
            if (comment.isNotEmpty()) append(' ').append(comment)
        }.lowercase(Locale.ROOT)

    fun buildTagSearchText(displayName: String, translatedName: String): String =
        if (translatedName.isEmpty()) {
            displayName.lowercase(Locale.ROOT)
        } else {
            "$displayName $translatedName".lowercase(Locale.ROOT)
        }

    fun fromUserPreview(
        ownerUid: Long,
        preview: UserPreview,
        existing: FollowingArtistProfileEntity?,
        existingTags: Map<String, FollowingArtistTagEntity>,
        now: Long,
    ): Pair<FollowingArtistProfileEntity, List<FollowingArtistTagEntity>>? {
        val user = preview.user ?: return null
        if (user.id <= 0L) return null

        val visibleIllusts = preview.illusts.filter { it.visible != false }
        val visibleNovels = preview.novels.orEmpty().filter { it.visible != false }

        var hasIllust = existing?.hasIllust == true
        var hasManga = existing?.hasManga == true
        var hasUgoira = existing?.hasUgoira == true
        var hasNovel = existing?.hasNovel == true
        var hasAi = existing?.hasAi == true
        var hasHandDrawn = existing?.hasHandDrawn == true
        var hasSfw = existing?.hasSfw == true
        var hasR18 = existing?.hasR18 == true
        var hasR18G = existing?.hasR18G == true

        val mergedTags = LinkedHashMap<String, FollowingArtistTagEntity>()

        fun absorbTag(tag: Tag, categoryMask: Int) {
            val display = tag.name?.takeIf { it.isNotBlank() } ?: return
            val key = display.lowercase(Locale.ROOT)
            val trans = tag.translated_name.orEmpty()
            classifyTagText(display, trans).let { flags ->
                if (flags.ugoira) hasUgoira = true
                if (flags.ai) hasAi = true
                if (flags.r18) hasR18 = true
                if (flags.r18g) hasR18G = true
            }
            val prev = mergedTags[key] ?: existingTags[key]
            val keptCount = prev?.workCount ?: 0
            val keptMask = (prev?.categoryMask ?: 0) or categoryMask
            val keptTrans = trans.ifEmpty { prev?.translatedName.orEmpty() }
            mergedTags[key] = FollowingArtistTagEntity(
                ownerUid = ownerUid,
                artistId = user.id,
                tagName = key,
                displayName = display,
                translatedName = keptTrans,
                workCount = keptCount,
                categoryMask = keptMask,
                searchText = buildTagSearchText(display, keptTrans),
            )
        }

        for (illust in visibleIllusts) {
            when (illust.type) {
                "manga" -> hasManga = true
                "ugoira" -> {
                    hasIllust = true
                    hasUgoira = true
                }
                else -> hasIllust = true
            }
            if (illust.illust_ai_type == 2) hasAi = true else hasHandDrawn = true
            when (illust.x_restrict ?: 0) {
                2 -> hasR18G = true
                1 -> hasR18 = true
                else -> hasSfw = true
            }
            val tagMask = if (illust.type == "manga") {
                FollowingArtistTagCategory.MANGA
            } else {
                FollowingArtistTagCategory.ILLUST
            }
            illust.tags.orEmpty().forEach { absorbTag(it, tagMask) }
        }

        for (novel in visibleNovels) {
            hasNovel = true
            if (novel.novel_ai_type == 2) hasAi = true else hasHandDrawn = true
            when (novel.x_restrict ?: 0) {
                2 -> hasR18G = true
                1 -> hasR18 = true
                else -> hasSfw = true
            }
            novel.tags.orEmpty().forEach { absorbTag(it, FollowingArtistTagCategory.NOVEL) }
        }

        val name = user.name.orEmpty()
        val account = user.account.orEmpty()
        val previewComment = user.comment.orEmpty()
        val comment = previewComment.ifEmpty { existing?.comment.orEmpty() }

        val profile = FollowingArtistProfileEntity(
            ownerUid = ownerUid,
            artistId = user.id,
            comment = comment,
            bioSearchText = buildBioSearchText(name, account, comment),
            illustCount = existing?.illustCount ?: -1,
            mangaCount = existing?.mangaCount ?: -1,
            novelCount = existing?.novelCount ?: -1,
            hasIllust = hasIllust || (existing?.illustCount ?: 0) > 0,
            hasManga = hasManga || (existing?.mangaCount ?: 0) > 0,
            hasUgoira = hasUgoira,
            hasNovel = hasNovel || (existing?.novelCount ?: 0) > 0,
            hasHandDrawn = hasHandDrawn,
            hasAi = hasAi,
            hasSfw = hasSfw,
            hasR18 = hasR18,
            hasR18G = hasR18G,
            hasProfileDetail = existing?.hasProfileDetail == true,
            hasFullTags = existing?.hasFullTags == true,
            updatedAt = now,
        )
        return profile to mergedTags.values.toList()
    }

    /** 用户正常访问画师主页（app-api `/v2/user/detail`）时被动合并简介与作品总数。 */
    fun mergeUserDetail(
        ownerUid: Long,
        existing: FollowingArtistProfileEntity?,
        user: User,
        illustCount: Int,
        mangaCount: Int,
        novelCount: Int,
        now: Long,
    ): FollowingArtistProfileEntity {
        val name = user.name.orEmpty()
        val account = user.account.orEmpty()
        val comment = user.comment ?: existing?.comment.orEmpty()
        val totalWorks = illustCount.coerceAtLeast(0) + mangaCount.coerceAtLeast(0) + novelCount.coerceAtLeast(0)
        return FollowingArtistProfileEntity(
            ownerUid = ownerUid,
            artistId = user.id,
            comment = comment,
            bioSearchText = buildBioSearchText(name, account, comment),
            illustCount = illustCount.coerceAtLeast(0),
            mangaCount = mangaCount.coerceAtLeast(0),
            novelCount = novelCount.coerceAtLeast(0),
            hasIllust = illustCount > 0 || existing?.hasIllust == true,
            hasManga = mangaCount > 0 || existing?.hasManga == true,
            hasUgoira = existing?.hasUgoira == true,
            hasNovel = novelCount > 0 || existing?.hasNovel == true,
            hasHandDrawn = existing?.hasHandDrawn == true || (totalWorks > 0 && existing?.hasAi != true),
            hasAi = existing?.hasAi == true,
            hasSfw = existing?.hasSfw == true || (totalWorks > 0 && existing?.hasR18 != true && existing?.hasR18G != true),
            hasR18 = existing?.hasR18 == true,
            hasR18G = existing?.hasR18G == true,
            hasProfileDetail = true,
            hasFullTags = existing?.hasFullTags == true,
            updatedAt = now,
        )
    }

    /** 用户正常访问画师主页（网页 `/ajax/user/{id}?full=1`）时被动补充简介。 */
    fun mergeWebUserDetail(
        ownerUid: Long,
        existing: FollowingArtistProfileEntity?,
        artistId: Long,
        detail: WebUserDetail,
        fallbackName: String,
        fallbackAccount: String,
        now: Long,
    ): FollowingArtistProfileEntity {
        val name = detail.name.orEmpty().ifEmpty { fallbackName }
        val comment = detail.comment ?: existing?.comment.orEmpty()
        return FollowingArtistProfileEntity(
            ownerUid = ownerUid,
            artistId = artistId,
            comment = comment,
            bioSearchText = buildBioSearchText(name, fallbackAccount, comment),
            illustCount = existing?.illustCount ?: -1,
            mangaCount = existing?.mangaCount ?: -1,
            novelCount = existing?.novelCount ?: -1,
            hasIllust = existing?.hasIllust == true,
            hasManga = existing?.hasManga == true,
            hasUgoira = existing?.hasUgoira == true,
            hasNovel = existing?.hasNovel == true,
            hasHandDrawn = existing?.hasHandDrawn == true,
            hasAi = existing?.hasAi == true,
            hasSfw = existing?.hasSfw == true,
            hasR18 = existing?.hasR18 == true,
            hasR18G = existing?.hasR18G == true,
            hasProfileDetail = true,
            hasFullTags = existing?.hasFullTags == true,
            updatedAt = now,
        )
    }

    /** 用户正常在画师主页打开「高级搜索」时被动合并该分类的全量作品标签与计数。 */
    fun mergeUserWorkTags(
        ownerUid: Long,
        existing: FollowingArtistProfileEntity?,
        existingTags: Map<String, FollowingArtistTagEntity>,
        artistId: Long,
        category: String,
        tags: List<UserWorkTag>,
        fallbackName: String,
        fallbackAccount: String,
        now: Long,
    ): Pair<FollowingArtistProfileEntity, List<FollowingArtistTagEntity>> {
        val mask = when (category) {
            "novels" -> FollowingArtistTagCategory.NOVEL
            "manga" -> FollowingArtistTagCategory.MANGA
            else -> FollowingArtistTagCategory.ILLUST
        }
        var hasIllust = existing?.hasIllust == true
        var hasManga = existing?.hasManga == true
        var hasNovel = existing?.hasNovel == true
        var hasUgoira = existing?.hasUgoira == true
        var hasAi = existing?.hasAi == true
        var hasR18 = existing?.hasR18 == true
        var hasR18G = existing?.hasR18G == true

        if (tags.isNotEmpty()) {
            when (category) {
                "illusts" -> hasIllust = true
                "manga" -> hasManga = true
                "novels" -> hasNovel = true
            }
        }

        val rows = LinkedHashMap<String, FollowingArtistTagEntity>(tags.size)
        for (item in tags) {
            val display = item.tag?.takeIf { it.isNotBlank() } ?: continue
            val key = display.lowercase(Locale.ROOT)
            val trans = item.tag_translation.orEmpty()
            val flags = classifyTagText(display, trans)
            if (flags.ugoira) hasUgoira = true
            if (flags.ai) hasAi = true
            if (flags.r18) hasR18 = true
            if (flags.r18g) hasR18G = true

            val prev = rows[key] ?: existingTags[key]
            val prevCount = prev?.workCount ?: 0
            val nextCount = if (item.cnt > 0) {
                if (prev != null && (prev.categoryMask and mask) == 0 && prevCount > 0) {
                    prevCount + item.cnt
                } else {
                    maxOf(prevCount, item.cnt)
                }
            } else {
                prevCount
            }
            val keptTrans = trans.ifEmpty { prev?.translatedName.orEmpty() }
            rows[key] = FollowingArtistTagEntity(
                ownerUid = ownerUid,
                artistId = artistId,
                tagName = key,
                displayName = display,
                translatedName = keptTrans,
                workCount = nextCount,
                categoryMask = (prev?.categoryMask ?: 0) or mask,
                searchText = buildTagSearchText(display, keptTrans),
            )
        }

        val comment = existing?.comment.orEmpty()
        val bioSearch = existing?.bioSearchText?.takeIf { it.isNotEmpty() }
            ?: buildBioSearchText(fallbackName, fallbackAccount, comment)
        val profile = FollowingArtistProfileEntity(
            ownerUid = ownerUid,
            artistId = artistId,
            comment = comment,
            bioSearchText = bioSearch,
            illustCount = existing?.illustCount ?: -1,
            mangaCount = existing?.mangaCount ?: -1,
            novelCount = existing?.novelCount ?: -1,
            hasIllust = hasIllust,
            hasManga = hasManga,
            hasUgoira = hasUgoira,
            hasNovel = hasNovel,
            hasHandDrawn = existing?.hasHandDrawn == true || (!hasAi && tags.isNotEmpty()),
            hasAi = hasAi,
            hasSfw = existing?.hasSfw == true || (!hasR18 && !hasR18G && tags.isNotEmpty()),
            hasR18 = hasR18,
            hasR18G = hasR18G,
            hasProfileDetail = existing?.hasProfileDetail == true,
            hasFullTags = true,
            updatedAt = now,
        )
        return profile to rows.values.toList()
    }

    /**
     * 供数据库迁移（v47 → v48）纯离线从存量 `bookmark_mirror_table` 的 `payloadJson` 解析出
     * 基础画师档案（作品类型 / AI / 手绘 / 分级 / 简介检索串），无需任何网络请求，也不依赖 Gson 初始化。
     */
    @JvmStatic
    fun parsePreviewProfileForMigration(
        ownerUid: Long,
        artistId: Long,
        payloadJson: String,
        fallbackName: String,
        now: Long,
    ): MigrationArtistSeed? = try {
        val root = JsonParser.parseString(payloadJson)
        if (!root.isJsonObject) {
            null
        } else {
            val obj = root.asJsonObject
            val userObj = obj.getAsJsonObjectOrNull("user")
            val name = userObj?.getStringOrEmpty("name")?.ifEmpty { fallbackName } ?: fallbackName
            val account = userObj?.getStringOrEmpty("account").orEmpty()
            val comment = userObj?.getStringOrEmpty("comment").orEmpty()

            var hasIllust = false
            var hasManga = false
            var hasUgoira = false
            var hasNovel = false
            var hasAi = false
            var hasHandDrawn = false
            var hasSfw = false
            var hasR18 = false
            var hasR18G = false

            val tags = LinkedHashMap<String, FollowingArtistTagEntity>()

            fun scanTags(workObj: JsonObject, categoryMask: Int) {
                val arr = workObj.get("tags")
                if (arr == null || !arr.isJsonArray) return
                for (el in arr.asJsonArray) {
                    if (!el.isJsonObject) continue
                    val tagObj = el.asJsonObject
                    val display = tagObj.getStringOrEmpty("name")
                    if (display.isBlank()) continue
                    val trans = tagObj.getStringOrEmpty("translated_name")
                    val flags = classifyTagText(display, trans)
                    if (flags.ugoira) hasUgoira = true
                    if (flags.ai) hasAi = true
                    if (flags.r18) hasR18 = true
                    if (flags.r18g) hasR18G = true
                    val key = display.lowercase(Locale.ROOT)
                    val prev = tags[key]
                    val keptTrans = trans.ifEmpty { prev?.translatedName.orEmpty() }
                    tags[key] = FollowingArtistTagEntity(
                        ownerUid = ownerUid,
                        artistId = artistId,
                        tagName = key,
                        displayName = display,
                        translatedName = keptTrans,
                        workCount = 0,
                        categoryMask = (prev?.categoryMask ?: 0) or categoryMask,
                        searchText = buildTagSearchText(display, keptTrans),
                    )
                }
            }

            obj.get("illusts")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { el ->
                if (!el.isJsonObject) return@forEach
                val w = el.asJsonObject
                if (w.isExplicitlyHidden()) return@forEach
                val workType = w.getStringOrEmpty("type")
                when (workType) {
                    "manga" -> hasManga = true
                    "ugoira" -> {
                        hasIllust = true
                        hasUgoira = true
                    }
                    else -> hasIllust = true
                }
                if (w.getIntOrDefault("illust_ai_type", 0) == 2) hasAi = true else hasHandDrawn = true
                when (w.getIntOrDefault("x_restrict", 0)) {
                    2 -> hasR18G = true
                    1 -> hasR18 = true
                    else -> hasSfw = true
                }
                val tagMask = if (workType == "manga") {
                    FollowingArtistTagCategory.MANGA
                } else {
                    FollowingArtistTagCategory.ILLUST
                }
                scanTags(w, tagMask)
            }

            obj.get("novels")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { el ->
                if (!el.isJsonObject) return@forEach
                val w = el.asJsonObject
                if (w.isExplicitlyHidden()) return@forEach
                hasNovel = true
                if (w.getIntOrDefault("novel_ai_type", 0) == 2) hasAi = true else hasHandDrawn = true
                when (w.getIntOrDefault("x_restrict", 0)) {
                    2 -> hasR18G = true
                    1 -> hasR18 = true
                    else -> hasSfw = true
                }
                scanTags(w, FollowingArtistTagCategory.NOVEL)
            }

            MigrationArtistSeed(
                profile = FollowingArtistProfileEntity(
                    ownerUid = ownerUid,
                    artistId = artistId,
                    comment = comment,
                    bioSearchText = buildBioSearchText(name, account, comment),
                    illustCount = -1,
                    mangaCount = -1,
                    novelCount = -1,
                    hasIllust = hasIllust,
                    hasManga = hasManga,
                    hasUgoira = hasUgoira,
                    hasNovel = hasNovel,
                    hasHandDrawn = hasHandDrawn,
                    hasAi = hasAi,
                    hasSfw = hasSfw,
                    hasR18 = hasR18,
                    hasR18G = hasR18G,
                    hasProfileDetail = false,
                    hasFullTags = false,
                    updatedAt = now,
                ),
                tags = tags.values.toList(),
            )
        }
    } catch (_: Throwable) {
        null
    }

    internal data class TagClassification(
        val ugoira: Boolean,
        val ai: Boolean,
        val r18: Boolean,
        val r18g: Boolean,
    )

    internal fun classifyTagText(tag: String, translated: String): TagClassification {
        val t = tag.lowercase(Locale.ROOT)
        val tr = translated.lowercase(Locale.ROOT)
        val ugoira = t.contains("うごイラ") || t.contains("ugoira") || t.contains("动图") ||
            tr.contains("うごイラ") || tr.contains("ugoira") || tr.contains("动图")
        val ai = t.contains("ai生成") || t.contains("aiイラスト") || t.contains("novelai") ||
            t.contains("stable diffusion") || t.contains("stablediffusion") ||
            tr.contains("ai生成") || t == "ai"
        val r18g = t.contains("r-18g") || tr.contains("r-18g")
        val r18 = !r18g && (t.contains("r-18") || tr.contains("r-18"))
        return TagClassification(ugoira = ugoira, ai = ai, r18 = r18, r18g = r18g)
    }

    private fun JsonObject.getAsJsonObjectOrNull(key: String): JsonObject? =
        get(key)?.takeIf { it.isJsonObject }?.asJsonObject

    private fun JsonObject.getStringOrEmpty(key: String): String =
        get(key)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()

    private fun JsonObject.getIntOrDefault(key: String, default: Int): Int =
        try {
            get(key)?.takeIf { it.isJsonPrimitive }?.asInt ?: default
        } catch (_: Throwable) {
            default
        }

    private fun JsonObject.isExplicitlyHidden(): Boolean {
        val visible: JsonElement = get("visible") ?: return false
        return visible.isJsonPrimitive && visible.asJsonPrimitive.isBoolean && !visible.asBoolean
    }
}

data class MigrationArtistSeed(
    val profile: FollowingArtistProfileEntity,
    val tags: List<FollowingArtistTagEntity>,
)
