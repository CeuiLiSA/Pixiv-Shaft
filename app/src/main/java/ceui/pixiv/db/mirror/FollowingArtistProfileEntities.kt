package ceui.pixiv.db.mirror

import androidx.room.Entity
import androidx.room.Index

/**
 * 已关注画师的本地档案缓存（v48，#1418）。
 *
 * **严格零额外批量请求原则**：本表绝不触发批量爬画师接口，所有字段只来自两个零额外网络成本的渠道：
 * 1. 关注镜像（`/v1/user/following`）原本就会带回的 `UserPreview`（最近插画/漫画/动图/小说预览）；
 * 2. 用户日常正常打开画师主页（`UserActivityV3`）或画师高级标签搜索（`UserTagSearchSheet`）时的被动旁路沉淀。
 *
 * 拆成独立表而不并入 `bookmark_mirror_table`：后者在每次增量刷新 `/v1/user/following` 时整行覆写，
 * 拆表可确保被动沉淀的画师简介与作品总数不被后续预览刷新冲掉。
 */
@Entity(
    tableName = "following_artist_profile_table",
    primaryKeys = ["ownerUid", "artistId"],
    indices = [
        Index(value = ["ownerUid", "hasProfileDetail"]),
    ],
)
data class FollowingArtistProfileEntity(
    val ownerUid: Long,
    val artistId: Long,
    /** 画师个人简介原文（来自已浏览画师主页被动缓存，或接口随附字段）。 */
    val comment: String,
    /** 简介检索列：小写归一的 `画师名 + 账号 + 个人简介`，不含标签，用于「按简介搜索」。 */
    val bioSearchText: String,
    /** 插画总数：-1 表示尚未浏览画师主页（仅按预览作品推断），>= 0 为主页返回的精确值。 */
    val illustCount: Int,
    /** 漫画总数：-1 表示未知，>= 0 为主页返回的精确值。 */
    val mangaCount: Int,
    /** 小说总数：-1 表示未知，>= 0 为主页返回的精确值。 */
    val novelCount: Int,
    val hasIllust: Boolean,
    val hasManga: Boolean,
    val hasUgoira: Boolean,
    val hasNovel: Boolean,
    val hasHandDrawn: Boolean,
    val hasAi: Boolean,
    val hasSfw: Boolean,
    val hasR18: Boolean,
    val hasR18G: Boolean,
    /** 是否已经由用户访问画师主页被动沉淀过完整简介与精确作品数。 */
    val hasProfileDetail: Boolean,
    /** 是否已经由用户打开画师高级标签搜索被动沉淀过全量标签。 */
    val hasFullTags: Boolean,
    val updatedAt: Long,
)

/**
 * 已关注画师的本地标签缓存表（v48，#1418）。
 *
 * 初始包含关注镜像预览作品的标签（`workCount = 0`）；当用户在画师主页点开「高级搜索」时，
 * 被动合并写入该画师对应分类的全量标签与精确作品计数（`workCount > 0`），不额外向 Pixiv 发起请求。
 */
@Entity(
    tableName = "following_artist_tag_table",
    primaryKeys = ["ownerUid", "artistId", "tagName"],
    indices = [
        Index(value = ["ownerUid", "artistId", "workCount"]),
        Index(value = ["ownerUid", "tagName"]),
    ],
)
data class FollowingArtistTagEntity(
    val ownerUid: Long,
    val artistId: Long,
    /** 小写归一后的标签原名，用于去重与主键。 */
    val tagName: String,
    val displayName: String,
    val translatedName: String,
    /** 画师该标签下的作品数（0 = 仅来自预览作品未知总数，> 0 = 来自全量标签接口的精确计数）。 */
    val workCount: Int,
    /** 分类位掩码：见 [FollowingArtistTagCategory]。 */
    val categoryMask: Int,
    /** 小写归一的 `displayName + " " + translatedName`，供子串与布尔组合检索。 */
    val searchText: String,
)

object FollowingArtistTagCategory {
    const val ILLUST = 1
    const val NOVEL = 2
    const val MANGA = 4
}

/** 当前账号已关注画师本地档案的覆盖概况，用于筛选面板透明告知用户本地缓存进度。 */
data class FollowingArtistCacheCoverage(
    val totalProfiles: Int,
    val withBioCount: Int,
    val withFullTagsCount: Int,
)
