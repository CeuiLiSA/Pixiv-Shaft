package ceui.pixiv.db.mirror

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 关注库全局检索（#1418）的 SQL 构造测试：
 * 1. 多书架联合（公开 + 悄悄）使用 `shelfKey IN (?, ?)` 并强制补 `targetId DESC` 兜底键；
 * 2. 布尔检索范围（综合 / 仅标签 / 仅简介）分别命中对应表与列；
 * 3. 画师作品属性多选为 AND；
 * 4. 合并 `bookmark_mirror_tag_table` 与 `following_artist_tag_table`；
 * 5. 参数数量与占位符严格一致且防注入。
 */
class FollowingGlobalSearchQueryTest {

    private val publicShelf = "2:0:12345"
    private val privateShelf = "2:1:12345"

    @Test
    fun `公开加悄悄联合检索用 IN 并在收藏排序下补 targetId 兜底键`() {
        val filter = BookmarkFilter(
            shelfKey = publicShelf,
            extraShelfKeys = listOf(privateShelf),
            sort = BookmarkSort.BOOKMARK_NEWEST,
        )
        val query = BookmarkMirrorQuery.rows(filter, 30, 0)
        assertTrue(query.sql, query.sql.contains("shelfKey IN (?,?)"))
        assertTrue(query.sql, query.sql.contains("ORDER BY bookmarkSeq DESC, targetId DESC LIMIT"))
        val args = query.captureArgs()
        assertEquals(query.sql.count { it == '?' }, args.size)
        assertEquals(publicShelf, args[0])
        assertEquals(privateShelf, args[1])
    }

    @Test
    fun `仅标签范围使用布尔表达式匹配画师标签表与镜像标签表`() {
        val filter = BookmarkFilter(
            shelfKey = publicShelf,
            extraShelfKeys = listOf(privateShelf),
            keyword = "(原神 OR 崩坏) -AI",
            followingSearchScope = FollowingSearchScope.TAG,
        )
        val query = BookmarkMirrorQuery.rows(filter, 30, 0)
        assertTrue(query.sql, query.sql.contains("following_artist_tag_table"))
        assertTrue(query.sql, query.sql.contains("bookmark_mirror_tag_table"))
        assertTrue(query.sql, query.sql.contains(" OR "))
        assertTrue(query.sql, query.sql.contains("NOT ("))
        assertFalse(query.sql, query.sql.contains("bioSearchText"))
        assertFalse(query.sql, query.sql.contains("原神"))
        val args = query.captureArgs()
        assertEquals(query.sql.count { it == '?' }, args.size)
        assertTrue(args.toString(), args.contains("%原神%"))
        assertTrue(args.toString(), args.contains("%崩坏%"))
        assertTrue(args.toString(), args.contains("%ai%"))
    }

    @Test
    fun `仅简介范围同时匹配本地缓存简介与兜底名称列`() {
        val filter = BookmarkFilter(
            shelfKey = publicShelf,
            keyword = "接稿 OR fanbox -禁止转载",
            followingSearchScope = FollowingSearchScope.BIO,
        )
        val query = BookmarkMirrorQuery.rows(filter, 30, 0)
        assertTrue(query.sql, query.sql.contains("following_artist_profile_table"))
        assertTrue(query.sql, query.sql.contains("bioSearchText LIKE ?"))
        assertTrue(query.sql, query.sql.contains("LOWER(bookmark_mirror_table.authorName) LIKE ?"))
        assertFalse(query.sql, query.sql.contains("following_artist_tag_table"))
        assertEquals(query.sql.count { it == '?' }, query.captureArgs().size)
    }

    @Test
    fun `画师作品属性多选为 AND 且支持插画、漫画、动图、小说、手绘、AI、分级`() {
        val filter = BookmarkFilter(
            shelfKey = publicShelf,
            extraShelfKeys = listOf(privateShelf),
            followingAttributes = setOf(
                FollowingArtistAttribute.HAS_ILLUST,
                FollowingArtistAttribute.HAS_HAND_DRAWN,
                FollowingArtistAttribute.HAS_R18,
            ),
        )
        assertTrue(filter.hasAnyCondition)
        assertEquals(1, filter.activeConditionCount)
        val query = BookmarkMirrorQuery.rows(filter, 30, 0)
        assertTrue(query.sql, query.sql.contains("fp.hasIllust = 1"))
        assertTrue(query.sql, query.sql.contains("fp.hasHandDrawn = 1"))
        assertTrue(query.sql, query.sql.contains("fp.hasR18 = 1"))
        assertEquals(query.sql.count { it == '?' }, query.captureArgs().size)

        // count 查询复用完全一致的 WHERE
        val countQuery = BookmarkMirrorQuery.count(filter)
        assertTrue(countQuery.sql, countQuery.sql.contains("fp.hasIllust = 1"))
        assertTrue(countQuery.sql, countQuery.sql.contains("fp.hasR18 = 1"))
        assertEquals(countQuery.sql.count { it == '?' }, countQuery.captureArgs().size)
    }

    @Test
    fun `关注库标签云合并镜像标签表与全量画师标签表`() {
        val filter = BookmarkFilter(
            shelfKey = publicShelf,
            extraShelfKeys = listOf(privateShelf),
        )
        val query = BookmarkMirrorQuery.tagFacets(filter, 40)
        assertTrue(query.sql, query.sql.contains("following_artist_tag_table"))
        assertTrue(query.sql, query.sql.contains("UNION"))
        assertEquals(query.sql.count { it == '?' }, query.captureArgs().size)
    }

    @Test
    fun `综合范围对关注库也同时检索全量标签与被动简介`() {
        val filter = BookmarkFilter(
            shelfKey = publicShelf,
            keyword = "miku OR 东方",
            followingSearchScope = FollowingSearchScope.ALL,
        )
        val query = BookmarkMirrorQuery.rows(filter, 30, 0)
        assertTrue(query.sql, query.sql.contains("searchText LIKE ?"))
        assertTrue(query.sql, query.sql.contains("bioSearchText LIKE ?"))
        assertTrue(query.sql, query.sql.contains("following_artist_tag_table"))
        assertEquals(query.sql.count { it == '?' }, query.captureArgs().size)
    }
}
