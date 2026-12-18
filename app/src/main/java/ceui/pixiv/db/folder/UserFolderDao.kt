package ceui.pixiv.db.folder

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/** 批量查询画师/对象所属文件夹徽章的扁平投影行。 */
data class ItemFolderBadgeRow(
    val itemKey: String,
    val itemType: String,
    val targetId: String,
    val folderId: Long,
    val folderName: String,
    val colorHex: String,
    val material: Int,
)

/** 统一自定义文件夹本地镜像 DAO（v53，#1463）。 */
@Dao
interface UserFolderDao {

    @Query(
        "SELECT * FROM user_folder_table " +
            "WHERE ownerUid = :ownerUid " +
            "ORDER BY sortOrder ASC, updatedAt DESC, id DESC",
    )
    fun observeFolders(ownerUid: Long): Flow<List<UserFolderEntity>>

    @Query(
        "SELECT * FROM user_folder_table " +
            "WHERE ownerUid = :ownerUid " +
            "ORDER BY sortOrder ASC, updatedAt DESC, id DESC",
    )
    fun listFoldersSync(ownerUid: Long): List<UserFolderEntity>

    @Query("SELECT * FROM user_folder_table WHERE id = :folderId AND ownerUid = :ownerUid LIMIT 1")
    fun observeFolder(ownerUid: Long, folderId: Long): Flow<UserFolderEntity?>

    @Query("SELECT * FROM user_folder_table WHERE id = :folderId AND ownerUid = :ownerUid LIMIT 1")
    fun findFolderSync(ownerUid: Long, folderId: Long): UserFolderEntity?

    @Query(
        "SELECT * FROM user_folder_item_table " +
            "WHERE ownerUid = :ownerUid " +
            "ORDER BY addedAt DESC, itemKey ASC",
    )
    fun observeOwnerItems(ownerUid: Long): Flow<List<UserFolderItemEntity>>

    @Query(
        "SELECT * FROM user_folder_item_table " +
            "WHERE ownerUid = :ownerUid " +
            "ORDER BY addedAt DESC, itemKey ASC",
    )
    fun listOwnerItemsSync(ownerUid: Long): List<UserFolderItemEntity>

    @Query(
        "SELECT * FROM user_folder_item_table " +
            "WHERE folderId = :folderId AND ownerUid = :ownerUid " +
            "ORDER BY addedAt DESC, itemKey ASC",
    )
    fun observeFolderItems(ownerUid: Long, folderId: Long): Flow<List<UserFolderItemEntity>>

    @Query(
        "SELECT * FROM user_folder_item_table " +
            "WHERE folderId = :folderId AND ownerUid = :ownerUid " +
            "ORDER BY addedAt DESC, itemKey ASC",
    )
    fun listFolderItemsSync(ownerUid: Long, folderId: Long): List<UserFolderItemEntity>

    @Query(
        "SELECT folderId FROM user_folder_item_table " +
            "WHERE ownerUid = :ownerUid AND itemKey = :itemKey",
    )
    fun observeItemFolderIds(ownerUid: Long, itemKey: String): Flow<List<Long>>

    @Query(
        "SELECT folderId FROM user_folder_item_table " +
            "WHERE ownerUid = :ownerUid AND itemKey = :itemKey",
    )
    fun listItemFolderIdsSync(ownerUid: Long, itemKey: String): List<Long>

    @Query(
        "SELECT i.itemKey AS itemKey, i.itemType AS itemType, i.targetId AS targetId, " +
            "f.id AS folderId, f.name AS folderName, f.colorHex AS colorHex, f.material AS material " +
            "FROM user_folder_item_table i " +
            "INNER JOIN user_folder_table f ON f.id = i.folderId " +
            "WHERE i.ownerUid = :ownerUid AND i.itemType = :itemType " +
            "ORDER BY f.sortOrder ASC, f.updatedAt DESC, f.id DESC",
    )
    fun observeBadgesByType(ownerUid: Long, itemType: String): Flow<List<ItemFolderBadgeRow>>

    @Query(
        "SELECT COUNT(DISTINCT itemKey) FROM user_folder_item_table " +
            "WHERE ownerUid = :ownerUid AND itemType = :itemType",
    )
    fun observeDistinctItemCountByType(ownerUid: Long, itemType: String): Flow<Int>

    @Query("SELECT COUNT(DISTINCT itemKey) FROM user_folder_item_table WHERE ownerUid = :ownerUid")
    fun observeDistinctItemCount(ownerUid: Long): Flow<Int>

    /**
     * 严禁对父表 `user_folder_table` 使用 `OnConflictStrategy.REPLACE`：
     * SQLite 的 `INSERT OR REPLACE` 会先 DELETE 旧行，触发外键 `ON DELETE CASCADE`
     * 清空该文件夹下全部 `user_folder_item_table` 成员！
     * 统一使用 `IGNORE` + `@Update` 事务原位更新，零级联误删。
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertFolderIgnore(folder: UserFolderEntity): Long

    @Update
    fun updateFolderRow(folder: UserFolderEntity): Int

    @Transaction
    fun upsertFolder(folder: UserFolderEntity): Long {
        val inserted = insertFolderIgnore(folder)
        if (inserted != -1L) return inserted
        updateFolderRow(folder)
        return folder.id
    }

    @Transaction
    fun upsertFolders(folders: List<UserFolderEntity>) {
        for (folder in folders) {
            upsertFolder(folder)
        }
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertItem(item: UserFolderItemEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertItems(items: List<UserFolderItemEntity>)

    @Query("DELETE FROM user_folder_table WHERE id = :folderId AND ownerUid = :ownerUid")
    fun deleteFolder(ownerUid: Long, folderId: Long)

    @Query("DELETE FROM user_folder_item_table WHERE folderId = :folderId AND ownerUid = :ownerUid")
    fun deleteItemsOfFolder(ownerUid: Long, folderId: Long)

    @Query(
        "DELETE FROM user_folder_item_table " +
            "WHERE folderId = :folderId AND ownerUid = :ownerUid AND itemKey = :itemKey",
    )
    fun deleteItem(ownerUid: Long, folderId: Long, itemKey: String)

    @Query("DELETE FROM user_folder_item_table WHERE ownerUid = :ownerUid AND itemKey = :itemKey")
    fun deleteItemFromAllFolders(ownerUid: Long, itemKey: String)

    @Query("DELETE FROM user_folder_table WHERE ownerUid = :ownerUid")
    fun deleteAllFoldersOfOwner(ownerUid: Long)

    @Query("DELETE FROM user_folder_item_table WHERE ownerUid = :ownerUid")
    fun deleteAllItemsOfOwner(ownerUid: Long)

    @Transaction
    fun replaceOwnerSnapshot(
        ownerUid: Long,
        folders: List<UserFolderEntity>,
        items: List<UserFolderItemEntity>,
    ) {
        deleteAllItemsOfOwner(ownerUid)
        deleteAllFoldersOfOwner(ownerUid)
        if (folders.isNotEmpty()) {
            upsertFolders(folders)
        }
        if (items.isNotEmpty()) {
            upsertItems(items)
        }
    }

    @Transaction
    fun replaceFolderWithItems(
        ownerUid: Long,
        folder: UserFolderEntity,
        items: List<UserFolderItemEntity>,
    ) {
        upsertFolder(folder)
        deleteItemsOfFolder(ownerUid, folder.id)
        if (items.isNotEmpty()) {
            upsertItems(items)
        }
    }

    @Transaction
    fun replaceItemMemberships(
        ownerUid: Long,
        itemKey: String,
        targetFolderIds: List<Long>,
        snapshot: FolderItemSnapshot,
        timestampMs: Long,
    ) {
        val existingByFolder = listOwnerItemsSync(ownerUid)
            .filter { it.itemKey == itemKey }
            .associateBy { it.folderId }
        deleteItemFromAllFolders(ownerUid, itemKey)
        if (targetFolderIds.isEmpty()) return
        val rows = targetFolderIds.distinct().map { fid ->
            val prev = existingByFolder[fid]
            UserFolderItemEntity(
                folderId = fid,
                ownerUid = ownerUid,
                itemKey = itemKey,
                itemType = snapshot.itemType.apiValue,
                targetId = snapshot.targetId,
                title = snapshot.title.ifBlank { prev?.title.orEmpty() },
                subtitle = snapshot.subtitle.ifBlank { prev?.subtitle.orEmpty() },
                avatarUrl = snapshot.avatarUrl.ifBlank { prev?.avatarUrl.orEmpty() },
                previewImageUrl = snapshot.previewImageUrl.ifBlank { prev?.previewImageUrl.orEmpty() },
                metaJson = if (snapshot.metaJson.isNotBlank() && snapshot.metaJson != "{}") {
                    snapshot.metaJson
                } else {
                    prev?.metaJson ?: "{}"
                },
                addedAt = prev?.addedAt ?: timestampMs,
            )
        }
        upsertItems(rows)
    }

    @Transaction
    fun purgeOwner(ownerUid: Long) {
        deleteAllItemsOfOwner(ownerUid)
        deleteAllFoldersOfOwner(ownerUid)
    }
}
