package ceui.lisa.database

import androidx.lifecycle.LiveData
import androidx.room.*

@Dao
interface SearchDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(searchEntity: SearchEntity)

    @Query("SELECT * FROM search_table WHERE id = :id LIMIT 1")
    fun getSearchEntity(id: Int): SearchEntity

    @Query("SELECT * FROM search_table WHERE id = :id LIMIT 1")
    fun findSearchEntity(id: Int): SearchEntity?

    @Delete
    fun deleteSearchEntity(searchEntity: SearchEntity)

    @Query("DELETE FROM search_table")
    fun deleteAll()

    @Query("DELETE FROM search_table WHERE pinned = 0")
    fun deleteAllUnpinned()

    @Query("DELETE FROM search_table WHERE pinned = 1")
    fun deleteAllPinned()

    // 固定标签全量返回，不能被 recent-history LIMIT 截掉（issue #524）
    @Query("SELECT * FROM search_table WHERE pinned = 1 ORDER BY searchTime DESC")
    fun getAllPinned(): List<SearchEntity>

    @Query("SELECT * FROM search_table WHERE pinned = 0 ORDER BY searchTime DESC LIMIT :limit")
    fun getRecentUnpinned(limit: Int): List<SearchEntity>

    // 全量本地搜索历史（不设 LIMIT，供「我置顶的内容 → 搜索历史」检索、计数与导出；沿用 (pinned, searchTime) 索引）
    @Query("SELECT * FROM search_table WHERE pinned = 0 ORDER BY searchTime DESC")
    fun getAllUnpinned(): List<SearchEntity>

    @get:Query("SELECT * FROM search_table")
    val allSearchEntities: List<SearchEntity>

    //添加一个屏蔽标签
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertMuteTag(muteEntity: MuteEntity)

    @Update
    fun updateMuteTag(muteEntity: MuteEntity)

    //删除所有屏蔽的标签
    @Query("DELETE FROM tag_mute_table WHERE type = 0")
    fun deleteAllMutedTags()

    // 标签白名单（type = 5）。语义同下面那一批，只是换了个 type——表结构、TagsBean JSON
    // 都没有新增列，所以不需要 Room schema 迁移。
    @Query("DELETE FROM tag_mute_table WHERE type = 5")
    fun deleteAllAllowTags()

    @Query("DELETE FROM tag_mute_table WHERE type = 3")
    fun deleteAllMutedUsers()

    @get:Query("SELECT * FROM tag_mute_table WHERE type = 0 ORDER BY searchTime DESC ")
    val allMutedTags: List<MuteEntity>

    @get:Query("SELECT * FROM tag_mute_table WHERE type = 5 ORDER BY searchTime DESC ")
    val allAllowTags: List<MuteEntity>

    @get:Query("SELECT * FROM tag_mute_table WHERE type = 1 OR type = 2 ORDER BY searchTime DESC ")
    val mutedWorks: List<MuteEntity>

    /**
     * 某一类屏蔽作品的 id 全集（不带 tagJson）。
     *
     * 给 [ceui.pixiv.ui.common.MutedWorkStore] 预热内存名单用：判定跑在列表 bind 的热路径上，
     * 只需要 id，不该把每行几 KB 的作品 JSON 也读出来再扔掉。
     *
     * 「某个作品是否被屏蔽」一律问 store 的内存名单，不要为此再加按 type 拉全表的查询：
     * [ceui.lisa.core.Mapper] 是逐条判的，那种查询每调一次就把每行的作品 JSON 读出来再扔掉
     *（此前的 `mutedIllusts` / `mutedNovels` 就是这么用的，已删）。整表带 JSON 的读只有
     * 「屏蔽记录」页需要，走 [mutedWorks]。
     */
    @Query("SELECT id FROM tag_mute_table WHERE type = :type")
    fun getMutedWorkIds(type: Int): List<Long>

    @Query("SELECT * FROM tag_mute_table WHERE type = 3 ORDER BY searchTime DESC LIMIT :limit OFFSET :offset")
    fun getMutedUser(limit: Int, offset: Int): List<MuteEntity>

    @Query("SELECT * FROM tag_mute_table WHERE type = 3 AND id = :userID LIMIT 1")
    fun getUserMuteEntityByID(userID: Long): MuteEntity?

    // 标签屏蔽记录的 id 就是 tag 名的 hashCode，见 PixivOperate.muteTag
    @Query("SELECT * FROM tag_mute_table WHERE type = 0 AND id = :tagId LIMIT 1")
    fun getTagMuteEntityByID(tagId: Int): MuteEntity?

    @Query("SELECT * FROM tag_mute_table WHERE type = 5 AND id = :tagId LIMIT 1")
    fun getAllowTagEntityByID(tagId: Int): MuteEntity?

    @Query("SELECT * FROM tag_mute_table WHERE type = 3 AND id = :userID LIMIT 1")
    fun getUserMuteEntityByIDLiveData(userID: Long): LiveData<MuteEntity>

    @Query("SELECT * FROM tag_mute_table WHERE type = 1 AND id = :illustId LIMIT 1")
    fun getIllustMuteEntityByID(illustId: Long): LiveData<MuteEntity>

    @Query("SELECT * FROM tag_mute_table WHERE type = 4 AND id = :userID LIMIT 1")
    fun getBlockMuteEntityByID(userID: Long): MuteEntity?

    @Delete
    fun deleteMuteEntity(muteEntity: MuteEntity)

    @get:Query("SELECT * FROM tag_mute_table")
    val allMuteEntities: List<MuteEntity>

    @Delete
    fun unMuteTag(userEntity: MuteEntity)
}