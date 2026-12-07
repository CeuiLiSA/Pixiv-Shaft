package ceui.pixiv.db.mirror

import android.app.Application
import androidx.room.Room
import ceui.lisa.database.AppDatabase
import ceui.lisa.models.ProfileBean
import ceui.lisa.models.UserDetailResponse
import ceui.loxia.User
import ceui.pixiv.api.model.UserWorkTag
import ceui.pixiv.api.model.WebUserDetail
import ceui.pixiv.session.SessionManager
import dagger.Lazy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 覆盖 [FollowingArtistPassiveCache] 的差量写入、Web/App 详情防乒乓覆写、
 * 标签分批提交与按 `shelfKey` 清理失联画师逻辑。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class FollowingArtistPassiveCacheTest {

    private lateinit var db: AppDatabase
    private lateinit var cache: FollowingArtistPassiveCache

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        cache = FollowingArtistPassiveCache(
            profileDaoLazy = Lazy { db.followingArtistProfileDao() },
            mirrorDaoLazy = Lazy { db.bookmarkMirrorDao() },
            sessionManager = SessionManager,
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `App 与 Web 详情交替写入时不乒乓覆写 bioSearchText 并跳过无变更写库`() {
        val ownerUid = 100L
        val artistId = 42L
        val detail = UserDetailResponse().apply {
            user = User(
                id = artistId,
                name = "Mika Art",
                account = "mika_art",
                comment = "Open for work",
                is_followed = true,
            )
            profile = ProfileBean().apply {
                total_illusts = 120
                total_manga = 5
                total_novels = 2
            }
        }
        val webDetail = WebUserDetail(
            userId = artistId.toString(),
            name = "Mika Art",
            isFollowed = true,
            comment = "Open for work",
        )

        // 首次写入（t = 1000）
        cache.recordUserDetailSync(ownerUid, detail, now = 1_000L)
        val afterFirst = db.followingArtistProfileDao().findProfile(ownerUid, artistId)
        assertNotNull(afterFirst)
        assertEquals("mika art mika_art open for work", afterFirst!!.bioSearchText)
        assertEquals(1_000L, afterFirst.updatedAt)

        // Web 详情紧接着到达（t = 2000）：不应抹掉 account，也不应触发无意义写库
        cache.recordWebUserDetailSync(ownerUid, artistId, webDetail, now = 2_000L)
        val afterWeb = db.followingArtistProfileDao().findProfile(ownerUid, artistId)!!
        assertEquals("mika art mika_art open for work", afterWeb.bioSearchText)
        assertEquals(1_000L, afterWeb.updatedAt)

        // 再次进入画师主页（t = 3000）：App 详情仍无变更，跳过写库
        cache.recordUserDetailSync(ownerUid, detail, now = 3_000L)
        val afterRepeat = db.followingArtistProfileDao().findProfile(ownerUid, artistId)!!
        assertEquals(1_000L, afterRepeat.updatedAt)

        // 画师昵称改为前缀子串 "Mika"（t = 4000）：应识别出变更并更新
        cache.recordWebUserDetailSync(
            ownerUid,
            artistId,
            webDetail.copy(name = "Mika"),
            now = 4_000L,
        )
        val afterRename = db.followingArtistProfileDao().findProfile(ownerUid, artistId)!!
        assertEquals("mika open for work", afterRename.bioSearchText)
        assertEquals(4_000L, afterRename.updatedAt)
    }

    @Test
    fun `超过 200 条画师标签分批写入且重复调用无变更时跳过写库`() {
        val ownerUid = 100L
        val artistId = 77L
        insertFollowedMirrorRow(ownerUid, artistId, MirrorRestrict.PUBLIC, "BatchArtist")

        val tags = (1..450).map { i ->
            UserWorkTag(tag = "Tag$i", tag_translation = "标签$i", cnt = i)
        }
        cache.recordUserWorkTagsSync(ownerUid, artistId, "illusts", tags, now = 1_000L)

        val profile = db.followingArtistProfileDao().findProfile(ownerUid, artistId)!!
        assertTrue(profile.hasFullTags)
        assertEquals(1_000L, profile.updatedAt)
        assertEquals(450, db.followingArtistProfileDao().findTagsOfArtist(ownerUid, artistId).size)

        // 重复打开高级搜索：全部标签与档案未变更，应跳过写库
        cache.recordUserWorkTagsSync(ownerUid, artistId, "illusts", tags, now = 5_000L)
        val afterRepeat = db.followingArtistProfileDao().findProfile(ownerUid, artistId)!!
        assertEquals(1_000L, afterRepeat.updatedAt)
    }

    @Test
    fun `pruneUnfollowedSync 保留公开与悄悄关注画师并清理已取关画师`() {
        val ownerUid = 100L
        insertFollowedMirrorRow(ownerUid, 1L, MirrorRestrict.PUBLIC, "PubArtist")
        insertFollowedMirrorRow(ownerUid, 2L, MirrorRestrict.PRIVATE, "PrivArtist")

        val profileDao = db.followingArtistProfileDao()
        listOf(1L, 2L, 3L).forEach { id ->
            profileDao.upsertProfile(
                FollowingArtistProfileEntity(
                    ownerUid = ownerUid,
                    artistId = id,
                    comment = "bio$id",
                    bioSearchText = "bio$id",
                    illustCount = 1,
                    mangaCount = 0,
                    novelCount = 0,
                    hasIllust = true,
                    hasManga = false,
                    hasUgoira = false,
                    hasNovel = false,
                    hasHandDrawn = true,
                    hasAi = false,
                    hasSfw = true,
                    hasR18 = false,
                    hasR18G = false,
                    hasProfileDetail = true,
                    hasFullTags = false,
                    updatedAt = 100L,
                ),
            )
            profileDao.upsertTags(
                listOf(
                    FollowingArtistTagEntity(
                        ownerUid = ownerUid,
                        artistId = id,
                        tagName = "t$id",
                        displayName = "T$id",
                        translatedName = "",
                        workCount = 1,
                        categoryMask = FollowingArtistTagCategory.ILLUST,
                        searchText = "t$id",
                    ),
                ),
            )
        }

        cache.pruneUnfollowedSync(ownerUid)

        assertNotNull(profileDao.findProfile(ownerUid, 1L))
        assertNotNull(profileDao.findProfile(ownerUid, 2L))
        assertNull(profileDao.findProfile(ownerUid, 3L))
        assertEquals(1, profileDao.findTagsOfArtist(ownerUid, 1L).size)
        assertEquals(1, profileDao.findTagsOfArtist(ownerUid, 2L).size)
        assertTrue(profileDao.findTagsOfArtist(ownerUid, 3L).isEmpty())
    }

    private fun insertFollowedMirrorRow(
        ownerUid: Long,
        artistId: Long,
        restrict: MirrorRestrict,
        name: String,
    ) {
        val shelf = BookmarkShelf(ownerUid, MirrorContentType.USER, restrict)
        db.bookmarkMirrorDao().insertRows(
            listOf(
                BookmarkMirrorEntity(
                    shelfKey = shelf.key,
                    targetId = artistId,
                    ownerUid = ownerUid,
                    contentType = MirrorContentType.USER.code,
                    restrictCode = restrict.code,
                    bookmarkSeq = -artistId,
                    payloadJson = "{}",
                    title = "",
                    authorId = artistId,
                    authorName = name,
                    workType = "user",
                    pageCount = 0,
                    width = 0,
                    height = 0,
                    aspectRatio = 0f,
                    orientation = 0,
                    totalBookmarks = 0,
                    totalView = 0,
                    textLength = 0,
                    createDateMs = 0L,
                    aiType = 0,
                    xRestrict = 0,
                    sanityLevel = 0,
                    isVisible = true,
                    isMuted = false,
                    seriesId = 0L,
                    tagCount = 0,
                    searchText = name.lowercase(),
                    syncedAt = 100L,
                    generation = 1,
                ),
            ),
        )
    }
}
