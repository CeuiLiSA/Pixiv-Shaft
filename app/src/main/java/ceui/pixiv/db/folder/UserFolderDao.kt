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

    @Query("SELECT id FROM user_folder_table WHERE ownerUid = :ownerUid")
    fun listFolderIdsSync(ownerUid: Long): List<Long>

    @Query(
        "SELECT * FROM user_folder_item_table " +
            "WHERE ownerUid = :ownerUid AND itemKey = :itemKey " +
            "ORDER BY addedAt DESC, folderId ASC",
    )
    fun listOwnerItemsByKeySync(ownerUid: Long, itemKey: String): List<UserFolderItemEntity>

    @Query(
        "UPDATE user_folder_table SET updatedAt = :updatedAt " +
            "WHERE ownerUid = :ownerUid AND id IN (:folderIds)",
    )
    fun touchFolders(ownerUid: Long, folderIds: List<Long>, updatedAt: Long)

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

    /**
     * 原子更新某对象在本地的文件夹归属：
     * 1. 仅按 `(ownerUid, itemKey)` 查已有行（不扫全表），并从同对象其他文件夹行回填缺失的预览图/头像/元信息，
     *    防止跨文件夹移动时丢失富快照；
     * 2. 过滤本地尚不存在的父文件夹 ID，避免外键约束异常，返回是否存在缺失父文件夹（供仓库补拉云端同步）；
     * 3. 同步推进新增/移出所涉及文件夹的 `updatedAt`，保证「最近更新」排序即时生效。
     */
    @Transaction
    fun replaceItemMemberships(
        ownerUid: Long,
        itemKey: String,
        targetFolderIds: List<Long>,
        snapshot: FolderItemSnapshot,
        timestampMs: Long,
    ): Boolean {
        val existingRows = listOwnerItemsByKeySync(ownerUid, itemKey)
        val existingByFolder = existingRows.associateBy { it.folderId }
        val knownFolderIds = listFolderIdsSync(ownerUid).toSet()
        val dedupedTargetIds = targetFolderIds.distinct()
        val validTargetIds = dedupedTargetIds.filter { it in knownFolderIds }
        val hasMissingLocalFolder = validTargetIds.size != dedupedTargetIds.size

        val fallbackTitle = existingRows.firstOrNull { it.title.isNotBlank() }?.title.orEmpty()
        val fallbackSubtitle = existingRows.firstOrNull { it.subtitle.isNotBlank() }?.subtitle.orEmpty()
        val fallbackAvatar = existingRows.firstOrNull { it.avatarUrl.isNotBlank() }?.avatarUrl.orEmpty()
        val fallbackPreview = existingRows.firstOrNull { it.previewImageUrl.isNotBlank() }?.previewImageUrl.orEmpty()
        val fallbackMeta = existingRows.firstOrNull { it.metaJson.isNotBlank() && it.metaJson != "{}" }?.metaJson ?: "{}"

        val prevIds = existingByFolder.keys
        val nextIds = validTargetIds.toSet()
        val touchedFolderIds = ((prevIds - nextIds) + (nextIds - prevIds)).filter { it in knownFolderIds }

        deleteItemFromAllFolders(ownerUid, itemKey)
        if (validTargetIds.isNotEmpty()) {
            val rows = validTargetIds.map { fid ->
                val prev = existingByFolder[fid]
                UserFolderItemEntity(
                    folderId = fid,
                    ownerUid = ownerUid,
                    itemKey = itemKey,
                    itemType = snapshot.itemType.apiValue,
                    targetId = snapshot.targetId,
                    title = snapshot.title.ifBlank { prev?.title?.ifBlank { fallbackTitle } ?: fallbackTitle },
                    subtitle = snapshot.subtitle.ifBlank { prev?.subtitle?.ifBlank { fallbackSubtitle } ?: fallbackSubtitle },
                    avatarUrl = snapshot.avatarUrl.ifBlank { prev?.avatarUrl?.ifBlank { fallbackAvatar } ?: fallbackAvatar },
                    previewImageUrl = snapshot.previewImageUrl.ifBlank {
                        prev?.previewImageUrl?.ifBlank { fallbackPreview } ?: fallbackPreview
                    },
                    metaJson = if (snapshot.metaJson.isNotBlank() && snapshot.metaJson != "{}") {
                        snapshot.metaJson
                    } else {
                        prev?.metaJson?.takeIf { it.isNotBlank() && it != "{}" } ?: fallbackMeta
                    },
                    addedAt = prev?.addedAt ?: timestampMs,
                )
            }
            upsertItems(rows)
        }
        if (touchedFolderIds.isNotEmpty()) {
            touchFolders(ownerUid, touchedFolderIds, timestampMs)
        }
        return hasMissingLocalFolder
    }

    @Transaction
    fun purgeOwner(ownerUid: Long) {
        deleteAllItemsOfOwner(ownerUid)
        deleteAllFoldersOfOwner(ownerUid)
    }
}
