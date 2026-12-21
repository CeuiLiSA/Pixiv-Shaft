package ceui.pixiv.db.folder

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import ceui.pixiv.api.model.UserPreview
import ceui.pixiv.ui.artlist.Artlist
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.Locale

/** 拟物化文件夹外观材质（对应 React Bits Folder 的 Solid / Glass / Matte 三态）。 */
enum class FolderMaterial(val code: Int) {
    SOLID(0),
    GLASS(1),
    MATTE(2),
    ;

    companion object {
        fun fromCode(code: Int): FolderMaterial = entries.firstOrNull { it.code == code } ?: SOLID
    }
}

/**
 * 统一文件夹系统支持的成员对象类型（#1463）：
 * - [ARTIST]：已关注画师（`targetId = artistId`）
 * - [ARTLIST]：画单（用户创建或收藏的画单，`targetId = artlistId`）
 * - [BOOKMARK_TAG]：Pixiv 收藏标签分组（公开/悄悄 × 插画/小说，`targetId = tagName`）
 */
enum class FolderItemType(val apiValue: String) {
    ARTIST("artist"),
    ARTLIST("artlist"),
    BOOKMARK_TAG("bookmark_tag"),
    ;

    companion object {
        fun fromApi(raw: String?): FolderItemType? =
            entries.firstOrNull { it.apiValue.equals(raw?.trim(), ignoreCase = true) }
    }
}

/** 规范化 `itemKey` 与各类型元数据编解码。 */
object FolderItemKey {
    /** Pixiv 官网/接口原生的用户收藏标签（打开时走 Pixiv 收藏标签接口）。 */
    const val BOOKMARK_TAG_SOURCE_PIXIV = "pixiv"

    /** 本地收藏库镜像里的作品标签筛选（打开时走本地收藏库预筛标签）。 */
    const val BOOKMARK_TAG_SOURCE_MIRROR = "mirror"

    fun artist(artistId: Long): String = "artist:$artistId"

    fun artlist(artlistId: Long): String = "artlist:$artlistId"

    fun bookmarkTag(workType: String, restrict: String, tagName: String): String {
        val normWork = if (workType.equals("novel", ignoreCase = true)) "novel" else "illust"
        val normRestrict = if (restrict.equals("private", ignoreCase = true)) "private" else "public"
        return "btag:$normWork:$normRestrict:${tagName.trim()}"
    }

    data class BookmarkTagMeta(
        val workType: String = "illust",
        val restrict: String = "public",
        val count: Int = 0,
        val translatedName: String = "",
        /** `"pixiv"` = Pixiv 收藏标签；`"mirror"` = 本地收藏库作品标签；空串兼容历史数据。 */
        val source: String = "",
    ) {
        val isNovel: Boolean get() = workType == "novel"
        val isPrivate: Boolean get() = restrict == "private"
        val isPixivSource: Boolean get() = source.equals(BOOKMARK_TAG_SOURCE_PIXIV, ignoreCase = true)

        fun toJson(): String {
            val obj = JsonObject()
            obj.addProperty("workType", if (isNovel) "novel" else "illust")
            obj.addProperty("restrict", if (isPrivate) "private" else "public")
            if (count > 0) obj.addProperty("count", count)
            if (translatedName.isNotBlank()) obj.addProperty("translatedName", translatedName.take(80))
            if (source == BOOKMARK_TAG_SOURCE_PIXIV || source == BOOKMARK_TAG_SOURCE_MIRROR) {
                obj.addProperty("source", source)
            }
            return obj.toString()
        }
    }

    data class ArtlistMeta(
        val ownerName: String = "",
        val workCount: Int = 0,
        val isMine: Boolean = false,
        val isNsfw: Boolean = false,
    ) {
        fun toJson(): String {
            val obj = JsonObject()
            if (ownerName.isNotBlank()) obj.addProperty("ownerName", ownerName.take(60))
            if (workCount > 0) obj.addProperty("workCount", workCount)
            if (isMine) obj.addProperty("isMine", true)
            if (isNsfw) obj.addProperty("isNsfw", true)
            return obj.toString()
        }
    }

    fun parseBookmarkTagMeta(metaJson: String?): BookmarkTagMeta {
        if (metaJson.isNullOrBlank()) return BookmarkTagMeta()
        return runCatching {
            val obj = JsonParser.parseString(metaJson).asJsonObject
            val workType = obj.get("workType")?.asString?.lowercase(Locale.ROOT)
                ?.takeIf { it == "illust" || it == "novel" } ?: "illust"
            val restrict = obj.get("restrict")?.asString?.lowercase(Locale.ROOT)
                ?.takeIf { it == "public" || it == "private" } ?: "public"
            val count = obj.get("count")?.asInt?.coerceAtLeast(0) ?: 0
            val translated = obj.get("translatedName")?.asString.orEmpty()
            val source = obj.get("source")?.asString?.lowercase(Locale.ROOT)
                ?.takeIf { it == BOOKMARK_TAG_SOURCE_PIXIV || it == BOOKMARK_TAG_SOURCE_MIRROR }
                .orEmpty()
            BookmarkTagMeta(workType, restrict, count, translated, source)
        }.getOrDefault(BookmarkTagMeta())
    }

    fun parseArtlistMeta(metaJson: String?): ArtlistMeta {
        if (metaJson.isNullOrBlank()) return ArtlistMeta()
        return runCatching {
            val obj = JsonParser.parseString(metaJson).asJsonObject
            ArtlistMeta(
                ownerName = obj.get("ownerName")?.asString.orEmpty(),
                workCount = obj.get("workCount")?.asInt?.coerceAtLeast(0) ?: 0,
                isMine = obj.get("isMine")?.asBoolean ?: false,
                isNsfw = obj.get("isNsfw")?.asBoolean ?: false,
            )
        }.getOrDefault(ArtlistMeta())
    }
}

/**
 * 统一自定义文件夹本地镜像实体（v53，#1463）。
 *
 * 云端 `/v1/folders` 为真源；本地 Room 作为账号隔离镜像缓存，
 * 用于零延迟渲染拟物化 3D 文件夹、筛选关注库与离线查看。
 */
@Entity(
    tableName = "user_folder_table",
    indices = [
        Index(value = ["ownerUid", "sortOrder", "updatedAt"]),
    ],
)
data class UserFolderEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val ownerUid: Long,
    val name: String,
    val description: String = "",
    /** `#RRGGBB`；空串表示跟随当前应用主题色。 */
    val colorHex: String = "",
    /** 见 [FolderMaterial.code]。 */
    val material: Int = FolderMaterial.SOLID.code,
    val sortOrder: Int = 0,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
) {
    val folderMaterial: FolderMaterial
        get() = FolderMaterial.fromCode(material)
}

/**
 * 统一文件夹成员归属本地镜像实体（v53，#1463）。
 *
 * 一个对象（画师 / 画单 / 收藏标签）可同时属于多个文件夹；删除文件夹级联清理归属，
 * 不影响 Pixiv 关注、收藏或画单本体。
 */
@Entity(
    tableName = "user_folder_item_table",
    primaryKeys = ["folderId", "itemKey"],
    foreignKeys = [
        ForeignKey(
            entity = UserFolderEntity::class,
            parentColumns = ["id"],
            childColumns = ["folderId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["ownerUid", "itemKey"]),
        Index(value = ["ownerUid", "itemType", "targetId"]),
        Index(value = ["folderId", "addedAt"]),
    ],
)
data class UserFolderItemEntity(
    val folderId: Long,
    val ownerUid: Long,
    val itemKey: String,
    /** `"artist"` / `"artlist"` / `"bookmark_tag"`。 */
    val itemType: String,
    val targetId: String,
    val title: String = "",
    val subtitle: String = "",
    val avatarUrl: String = "",
    val previewImageUrl: String = "",
    val metaJson: String = "{}",
    val addedAt: Long = 0L,
) {
    val type: FolderItemType
        get() = FolderItemType.fromApi(itemType) ?: FolderItemType.ARTIST

    val numericTargetId: Long?
        get() = targetId.toLongOrNull()

    fun toPreview(): FolderItemPreview = FolderItemPreview(
        itemKey = itemKey,
        itemType = type,
        targetId = targetId,
        title = title,
        subtitle = subtitle,
        avatarUrl = avatarUrl,
        previewImageUrl = previewImageUrl,
        metaJson = metaJson,
        addedAt = addedAt,
    )

    fun toSnapshot(): FolderItemSnapshot = FolderItemSnapshot(
        itemKey = itemKey,
        itemType = type,
        targetId = targetId,
        title = title,
        subtitle = subtitle,
        avatarUrl = avatarUrl,
        previewImageUrl = previewImageUrl,
        metaJson = metaJson,
    )
}

/** 拟物化 3D 文件夹里用于展示的一张插片预览卡。 */
data class FolderItemPreview(
    val itemKey: String,
    val itemType: FolderItemType,
    val targetId: String,
    val title: String,
    val subtitle: String = "",
    val avatarUrl: String = "",
    val previewImageUrl: String = "",
    val metaJson: String = "{}",
    val addedAt: Long = 0L,
) {
    val displayImageUrl: String
        get() = previewImageUrl.ifBlank { avatarUrl }

    val numericTargetId: Long?
        get() = targetId.toLongOrNull()
}

/** 文件夹概览聚合（驱动文件夹网格、关注库横滑架与选择面板）。 */
data class UserFolderSummary(
    val folder: UserFolderEntity,
    val itemCount: Int,
    val artistCount: Int,
    val artlistCount: Int,
    val bookmarkTagCount: Int,
    val previewCards: List<FolderItemPreview>,
) {
    val id: Long get() = folder.id
    val name: String get() = folder.name
    val description: String get() = folder.description
    val colorHex: String get() = folder.colorHex
    val material: FolderMaterial get() = folder.folderMaterial
    val collectionCount: Int get() = artlistCount + bookmarkTagCount
}

/** 轻量彩色徽章（展示在关注库画师卡、画单卡、收藏标签行上，零 N+1）。 */
data class FolderBadge(
    val folderId: Long,
    val name: String,
    val colorHex: String,
    val material: FolderMaterial = FolderMaterial.SOLID,
)

/** 任意对象（画师 / 画单 / 收藏标签）写入或归类时的统一快照。 */
data class FolderItemSnapshot(
    val itemKey: String,
    val itemType: FolderItemType,
    val targetId: String,
    val title: String = "",
    val subtitle: String = "",
    val avatarUrl: String = "",
    val previewImageUrl: String = "",
    val metaJson: String = "{}",
) {
    fun toApiPayload(): FolderItemPayload = FolderItemPayload(
        itemKey = itemKey,
        itemType = itemType.apiValue,
        targetId = targetId,
        title = title,
        subtitle = subtitle,
        avatarUrl = avatarUrl,
        previewImageUrl = previewImageUrl,
        metaJson = metaJson,
    )

    companion object {
        fun fromArtist(
            artistId: Long,
            name: String,
            account: String = "",
            avatarUrl: String = "",
            previewImageUrl: String = "",
        ): FolderItemSnapshot = FolderItemSnapshot(
            itemKey = FolderItemKey.artist(artistId),
            itemType = FolderItemType.ARTIST,
            targetId = artistId.toString(),
            title = name.trim().take(120),
            subtitle = account.trim().let { if (it.isNotEmpty() && !it.startsWith("@")) "@$it" else it }.take(120),
            avatarUrl = avatarUrl.trim(),
            previewImageUrl = previewImageUrl.trim(),
            metaJson = "{}",
        )

        fun fromUserPreview(preview: UserPreview): FolderItemSnapshot {
            val user = preview.user
            val artistId = user?.id ?: 0L
            val firstWorkUrl = preview.illusts.orEmpty()
                .firstOrNull { !it.image_urls?.medium.isNullOrBlank() || !it.image_urls?.square_medium.isNullOrBlank() }
                ?.let { it.image_urls?.medium ?: it.image_urls?.square_medium }
                ?: preview.novels.orEmpty().firstOrNull { !it.image_urls?.medium.isNullOrBlank() }?.image_urls?.medium
                ?: ""
            return fromArtist(
                artistId = artistId,
                name = user?.name.orEmpty(),
                account = user?.account.orEmpty(),
                avatarUrl = user?.profile_image_urls?.medium.orEmpty(),
                previewImageUrl = firstWorkUrl,
            )
        }

        fun fromArtlist(artlist: Artlist, currentUid: Long): FolderItemSnapshot {
            val coverUrl = artlist.cover?.image_urls?.medium
                ?: artlist.cover?.image_urls?.square_medium
                ?: artlist.previewWorks.orEmpty().firstOrNull()?.image_urls?.medium
                ?: ""
            val meta = FolderItemKey.ArtlistMeta(
                ownerName = artlist.ownerName,
                workCount = artlist.workCount,
                isMine = currentUid > 0L && artlist.uid == currentUid,
                isNsfw = artlist.isNsfw,
            )
            return FolderItemSnapshot(
                itemKey = FolderItemKey.artlist(artlist.id),
                itemType = FolderItemType.ARTLIST,
                targetId = artlist.id.toString(),
                title = artlist.name.trim().take(120),
                subtitle = artlist.ownerName.trim().take(120),
                avatarUrl = artlist.ownerAvatarUrl.orEmpty().trim(),
                previewImageUrl = coverUrl.trim(),
                metaJson = meta.toJson(),
            )
        }

        fun fromBookmarkTag(
            tagName: String,
            workType: String,
            restrict: String,
            count: Int = 0,
            translatedName: String = "",
            previewImageUrl: String = "",
            source: String = "",
        ): FolderItemSnapshot {
            val cleanTag = tagName.trim().take(120)
            val normWork = if (workType.equals("novel", ignoreCase = true)) "novel" else "illust"
            val normRestrict = if (restrict.equals("private", ignoreCase = true)) "private" else "public"
            val normSource = source.lowercase(Locale.ROOT)
                .takeIf { it == FolderItemKey.BOOKMARK_TAG_SOURCE_PIXIV || it == FolderItemKey.BOOKMARK_TAG_SOURCE_MIRROR }
                .orEmpty()
            val meta = FolderItemKey.BookmarkTagMeta(
                workType = normWork,
                restrict = normRestrict,
                count = count,
                translatedName = translatedName.trim(),
                source = normSource,
            )
            return FolderItemSnapshot(
                itemKey = FolderItemKey.bookmarkTag(normWork, normRestrict, cleanTag),
                itemType = FolderItemType.BOOKMARK_TAG,
                targetId = cleanTag,
                title = cleanTag,
                subtitle = translatedName.trim().take(120),
                avatarUrl = "",
                previewImageUrl = previewImageUrl.trim(),
                metaJson = meta.toJson(),
            )
        }
    }
}

/** 统一「添加内容」多选面板中的候选项（画师 / 画单 / 收藏标签）。 */
data class FolderPickerCandidate(
    val snapshot: FolderItemSnapshot,
    val secondaryLabel: String = "",
    val badgeText: String = "",
    val searchText: String = "",
)

/** 文件夹页列表排序方式。 */
enum class FolderSortMode {
    CUSTOM,
    RECENT_UPDATED,
    MOST_ITEMS,
    NAME_ASC,
}

/** 文件夹概览页内容类型筛选。 */
enum class FolderOverviewFilter {
    ALL,
    HAS_ARTISTS,
    HAS_COLLECTIONS,
}

/** 文件夹详情页内容类型筛选。 */
enum class FolderDetailTypeFilter {
    ALL,
    ARTIST,
    ARTLIST,
    BOOKMARK_TAG,
}

internal val folderGson: Gson = Gson()
