package ceui.pixiv.db.mirror

import ceui.loxia.Tag
import ceui.loxia.User
import ceui.pixiv.api.model.Illust
import ceui.pixiv.api.model.UserPreview
import ceui.pixiv.api.model.UserWorkTag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [FollowingArtistProfileMapper] 的「只升不降」被动合并语义测试（#1418）：
 * 验证后续 `/v1/user/following` 预览刷新不会覆盖已浏览画师主页沉淀的简介、精确作品数与全量标签计数。
 */
class FollowingArtistProfileMapperTest {

    @Test
    fun `后续预览刷新不冲掉被动沉淀的画师简介、精确作品数与标签计数`() {
        val artist = User(id = 42L, name = "Mika", account = "mika_art", comment = "Open for work")

        // 1. 用户浏览画师主页，被动写入简介与精确作品总数
        val fromDetail = FollowingArtistProfileMapper.mergeUserDetail(
            ownerUid = 100L,
            existing = null,
            user = artist,
            illustCount = 128,
            mangaCount = 5,
            novelCount = 2,
            now = 1_000L,
        )
        assertTrue(fromDetail.hasProfileDetail)
        assertEquals("Open for work", fromDetail.comment)
        assertEquals(128, fromDetail.illustCount)
        assertEquals(5, fromDetail.mangaCount)
        assertEquals(2, fromDetail.novelCount)

        // 2. 用户在画师主页打开「高级搜索」，被动写入全量标签与计数
        val (withFullTags, fullTagRows) = FollowingArtistProfileMapper.mergeUserWorkTags(
            ownerUid = 100L,
            existing = fromDetail,
            existingTags = emptyMap(),
            artistId = 42L,
            category = "illusts",
            tags = listOf(
                UserWorkTag(tag = "Genshin", tag_translation = "原神", cnt = 45),
                UserWorkTag(tag = "R-18", tag_translation = null, cnt = 12),
            ),
            fallbackName = "Mika",
            fallbackAccount = "mika_art",
            now = 2_000L,
        )
        assertTrue(withFullTags.hasFullTags)
        assertTrue(withFullTags.hasR18)
        val existingTagMap = fullTagRows.associateBy { it.tagName }
        assertEquals(45, existingTagMap["genshin"]?.workCount)

        // 3. 随后关注镜像刷新带回 UserPreview（不含 comment，也没有标签计数）
        val preview = UserPreview(
            user = User(id = 42L, name = "Mika", account = "mika_art", comment = null),
            illusts = listOf(
                Illust(
                    id = 9001L,
                    type = "illust",
                    visible = true,
                    illust_ai_type = 1,
                    x_restrict = 0,
                    tags = listOf(Tag(name = "Genshin", translated_name = "")),
                ),
            ),
            novels = emptyList(),
        )
        val (afterPreview, previewTagRows) = FollowingArtistProfileMapper.fromUserPreview(
            ownerUid = 100L,
            preview = preview,
            existing = withFullTags,
            existingTags = existingTagMap,
            now = 3_000L,
        )!!

        // 简介、精确作品数、hasProfileDetail、hasFullTags、hasR18 与标签计数全部保留
        assertEquals("Open for work", afterPreview.comment)
        assertTrue(afterPreview.bioSearchText.contains("open for work"))
        assertEquals(128, afterPreview.illustCount)
        assertEquals(5, afterPreview.mangaCount)
        assertEquals(2, afterPreview.novelCount)
        assertTrue(afterPreview.hasProfileDetail)
        assertTrue(afterPreview.hasFullTags)
        assertTrue(afterPreview.hasR18)
        assertTrue(afterPreview.hasSfw)
        assertTrue(afterPreview.hasHandDrawn)

        val genshinRow = previewTagRows.first { it.tagName == "genshin" }
        assertEquals(45, genshinRow.workCount)
        assertEquals("原神", genshinRow.translatedName)
    }

    @Test
    fun `漫画、插画、小说标签分类位掩码独立记录`() {
        val preview = UserPreview(
            user = User(id = 77L, name = "MangaAuthor", account = "manga_a"),
            illusts = listOf(
                Illust(
                    id = 1L,
                    type = "manga",
                    visible = true,
                    tags = listOf(Tag(name = "4koma", translated_name = "四格漫画")),
                ),
                Illust(
                    id = 2L,
                    type = "illust",
                    visible = true,
                    tags = listOf(Tag(name = "Original", translated_name = "原创")),
                ),
            ),
            novels = emptyList(),
        )
        val (_, previewTags) = FollowingArtistProfileMapper.fromUserPreview(
            ownerUid = 100L,
            preview = preview,
            existing = null,
            existingTags = emptyMap(),
            now = 1_000L,
        )!!
        val byKey = previewTags.associateBy { it.tagName }
        assertEquals(FollowingArtistTagCategory.MANGA, byKey["4koma"]?.categoryMask)
        assertEquals(FollowingArtistTagCategory.ILLUST, byKey["original"]?.categoryMask)

        val (_, mangaFullTags) = FollowingArtistProfileMapper.mergeUserWorkTags(
            ownerUid = 100L,
            existing = null,
            existingTags = byKey,
            artistId = 77L,
            category = "manga",
            tags = listOf(UserWorkTag(tag = "Original", tag_translation = "原创", cnt = 9)),
            fallbackName = "MangaAuthor",
            fallbackAccount = "manga_a",
            now = 2_000L,
        )
        val mergedOriginal = mangaFullTags.first { it.tagName == "original" }
        assertEquals(FollowingArtistTagCategory.ILLUST or FollowingArtistTagCategory.MANGA, mergedOriginal.categoryMask)
        assertEquals(9, mergedOriginal.workCount)
    }
}
