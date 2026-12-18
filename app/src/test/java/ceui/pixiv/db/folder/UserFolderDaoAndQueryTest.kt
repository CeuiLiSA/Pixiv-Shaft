package ceui.pixiv.db.folder

import android.app.Application
import androidx.room.Room
import ceui.lisa.database.AppDatabase
import ceui.pixiv.db.mirror.BookmarkFilter
import ceui.pixiv.db.mirror.BookmarkMirrorEntity
import ceui.pixiv.db.mirror.BookmarkMirrorQuery
import ceui.pixiv.db.mirror.BookmarkShelf
import ceui.pixiv.db.mirror.FollowingFolderFilter
import ceui.pixiv.db.mirror.MirrorContentType
import ceui.pixiv.db.mirror.MirrorRestrict
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 统一文件夹 DAO + 关注库文件夹 SQL 筛选联合验证（#1463）：
 * 1. 单文件夹可混合收纳画师 / 画单 / 含特殊字符（`/` `#` `%`）的收藏标签；
 * 2. 多账号严格隔离（UID 1001 与 UID 2002 互不可见，`purgeOwner` 只清目标账号）；
 * 3. `BookmarkMirrorQuery` 的 `InFolder` / `Unfiled` 与 `countUnfiledFollowingArtists` 真库执行精确命中。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class UserFolderDaoAndQueryTest {

    private lateinit var db: AppDatabase
    private lateinit var folderDao: UserFolderDao

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        ).allowMainThreadQueries().build()
        folderDao = db.userFolderDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `folder dao isolates owners and stores mixed artists artlists and special bookmark tags`() {
        folderDao.upsertFolders(
            listOf(
                UserFolderEntity(id = 1L, ownerUid = 1001L, name = "精选", colorHex = "#5227FF", material = 1, sortOrder = 0, createdAt = 10L, updatedAt = 10L),
                UserFolderEntity(id = 2L, ownerUid = 1001L, name = "风景", colorHex = "#0EA5E9", material = 0, sortOrder = 1, createdAt = 11L, updatedAt = 11L),
                UserFolderEntity(id = 3L, ownerUid = 2002L, name = "他人文件夹", colorHex = "", material = 2, sortOrder = 0, createdAt = 12L, updatedAt = 12L),
            ),
        )

        val specialTag = "R-18G / 风景 #光影 100%"
        val tagKey = FolderItemKey.bookmarkTag("illust", "public", specialTag)
        folderDao.upsertItems(
            listOf(
                UserFolderItemEntity(folderId = 1L, ownerUid = 1001L, itemKey = FolderItemKey.artist(88881L), itemType = "artist", targetId = "88881", title = "画师A", addedAt = 100L),
                UserFolderItemEntity(folderId = 1L, ownerUid = 1001L, itemKey = FolderItemKey.artlist(4201L), itemType = "artlist", targetId = "4201", title = "蓝调画单", addedAt = 101L),
                UserFolderItemEntity(folderId = 1L, ownerUid = 1001L, itemKey = tagKey, itemType = "bookmark_tag", targetId = specialTag, title = specialTag, addedAt = 102L),
                UserFolderItemEntity(folderId = 2L, ownerUid = 1001L, itemKey = FolderItemKey.artist(88881L), itemType = "artist", targetId = "88881", title = "画师A", addedAt = 103L),
                UserFolderItemEntity(folderId = 3L, ownerUid = 2002L, itemKey = FolderItemKey.artist(88881L), itemType = "artist", targetId = "88881", title = "画师A", addedAt = 104L),
            ),
        )

        assertEquals(2, folderDao.listFoldersSync(1001L).size)
        assertEquals(1, folderDao.listFoldersSync(2002L).size)
        assertEquals(setOf(1L, 2L), folderDao.listItemFolderIdsSync(1001L, FolderItemKey.artist(88881L)).toSet())
        assertEquals(listOf(1L), folderDao.listItemFolderIdsSync(1001L, tagKey))

        // 清理 1001 不影响 2002
        folderDao.purgeOwner(1001L)
        assertTrue(folderDao.listFoldersSync(1001L).isEmpty())
        assertTrue(folderDao.listOwnerItemsSync(1001L).isEmpty())
        assertEquals(1, folderDao.listFoldersSync(2002L).size)
        assertEquals(1, folderDao.listOwnerItemsSync(2002L).size)
    }

    @Test
    fun `bookmark mirror query filters following artists by InFolder and Unfiled accurately`() {
        val ownerUid = 1001L
        val shelf = BookmarkShelf(ownerUid, MirrorContentType.USER, MirrorRestrict.PUBLIC)
        val mirrorDao = db.bookmarkMirrorDao()

        val artists = listOf(101L, 102L, 103L).mapIndexed { idx, id ->
            BookmarkMirrorEntity(
                shelfKey = shelf.key,
                targetId = id,
                ownerUid = ownerUid,
                contentType = MirrorContentType.USER.code,
                restrictCode = MirrorRestrict.PUBLIC.code,
                bookmarkSeq = (100 - idx).toLong(),
                payloadJson = "{}",
                title = "",
                authorId = id,
                authorName = "Artist $id",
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
                searchText = "artist $id",
                syncedAt = 1L,
                generation = 1,
            )
        }
        mirrorDao.insertRows(artists)

        folderDao.upsertFolder(
            UserFolderEntity(id = 77L, ownerUid = ownerUid, name = "神仙画师", createdAt = 1L, updatedAt = 1L),
        )
        folderDao.upsertItems(
            listOf(
                UserFolderItemEntity(folderId = 77L, ownerUid = ownerUid, itemKey = FolderItemKey.artist(101L), itemType = "artist", targetId = "101", title = "Artist 101", addedAt = 10L),
                // 同文件夹里混入一个画单，不应干扰画师筛选
                UserFolderItemEntity(folderId = 77L, ownerUid = ownerUid, itemKey = FolderItemKey.artlist(999L), itemType = "artlist", targetId = "999", title = "画单", addedAt = 11L),
            ),
        )

        val inFolder = mirrorDao.rawRows(
            BookmarkMirrorQuery.rows(
                BookmarkFilter(shelfKey = shelf.key, folderFilter = FollowingFolderFilter.InFolder(77L)),
                limit = 30,
                offset = 0,
            ),
        )
        assertEquals(listOf(101L), inFolder.map { it.targetId })

        val unfiled = mirrorDao.rawRows(
            BookmarkMirrorQuery.rows(
                BookmarkFilter(shelfKey = shelf.key, folderFilter = FollowingFolderFilter.Unfiled),
                limit = 30,
                offset = 0,
            ),
        )
        assertEquals(listOf(102L, 103L), unfiled.map { it.targetId })
        assertEquals(2, mirrorDao.countUnfiledFollowingArtists(listOf(shelf.key), ownerUid))
    }

    @Test
    fun `updating or reordering folders preserves child items without triggering cascade delete`() {
        val ownerUid = 1001L
        val f1 = UserFolderEntity(
            id = 10L,
            ownerUid = ownerUid,
            name = "原始名称",
            colorHex = "#5227FF",
            material = FolderMaterial.SOLID.code,
            sortOrder = 0,
            createdAt = 100L,
            updatedAt = 100L,
        )
        val f2 = UserFolderEntity(
            id = 20L,
            ownerUid = ownerUid,
            name = "风景画单",
            colorHex = "#0EA5E9",
            material = FolderMaterial.GLASS.code,
            sortOrder = 1,
            createdAt = 101L,
            updatedAt = 101L,
        )
        folderDao.upsertFolders(listOf(f1, f2))
        folderDao.upsertItems(
            listOf(
                UserFolderItemEntity(folderId = 10L, ownerUid = ownerUid, itemKey = FolderItemKey.artist(501L), itemType = "artist", targetId = "501", title = "A", addedAt = 1L),
                UserFolderItemEntity(folderId = 10L, ownerUid = ownerUid, itemKey = FolderItemKey.artlist(601L), itemType = "artlist", targetId = "601", title = "L", addedAt = 2L),
                UserFolderItemEntity(folderId = 20L, ownerUid = ownerUid, itemKey = FolderItemKey.bookmarkTag("illust", "public", "风景"), itemType = "bookmark_tag", targetId = "风景", title = "风景", addedAt = 3L),
            ),
        )

        // 单条更新外观：不得级联清空 user_folder_item_table
        folderDao.upsertFolder(f1.copy(name = "改名后的精选", colorHex = "#10B981", material = FolderMaterial.MATTE.code, updatedAt = 200L))
        assertEquals(2, folderDao.listFolderItemsSync(ownerUid, 10L).size)
        assertEquals("改名后的精选", folderDao.findFolderSync(ownerUid, 10L)?.name)

        // 批量重排 sortOrder：不得级联清空任何文件夹的子项
        folderDao.upsertFolders(
            listOf(
                f2.copy(sortOrder = 0),
                f1.copy(name = "改名后的精选", colorHex = "#10B981", material = FolderMaterial.MATTE.code, sortOrder = 1, updatedAt = 200L),
            ),
        )
        assertEquals(2, folderDao.listFolderItemsSync(ownerUid, 10L).size)
        assertEquals(1, folderDao.listFolderItemsSync(ownerUid, 20L).size)
        assertEquals(listOf(20L, 10L), folderDao.listFoldersSync(ownerUid).map { it.id })

        // 真正删除文件夹时，外键级联仍应正确清理子项
        folderDao.deleteFolder(ownerUid, 10L)
        assertTrue(folderDao.listFolderItemsSync(ownerUid, 10L).isEmpty())
        assertEquals(1, folderDao.listFolderItemsSync(ownerUid, 20L).size)
    }
}
