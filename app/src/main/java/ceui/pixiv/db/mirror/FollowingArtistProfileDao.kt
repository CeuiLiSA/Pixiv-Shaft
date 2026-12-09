package ceui.pixiv.db.mirror

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

/**
 * 已关注画师本地档案与标签缓存的 DAO（v48，#1418）。
 * 所有写入均为纯本地被动合并，不触发任何网络请求。
 */
@Dao
interface FollowingArtistProfileDao {

    @Query("SELECT * FROM following_artist_profile_table WHERE ownerUid = :ownerUid AND artistId = :artistId LIMIT 1")
    fun findProfile(ownerUid: Long, artistId: Long): FollowingArtistProfileEntity?

    @Query("SELECT * FROM following_artist_profile_table WHERE ownerUid = :ownerUid AND artistId IN (:artistIds)")
    fun findProfilesByIds(ownerUid: Long, artistIds: List<Long>): List<FollowingArtistProfileEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertProfile(profile: FollowingArtistProfileEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertProfiles(profiles: List<FollowingArtistProfileEntity>)

    @Query("SELECT * FROM following_artist_tag_table WHERE ownerUid = :ownerUid AND artistId = :artistId")
    fun findTagsOfArtist(ownerUid: Long, artistId: Long): List<FollowingArtistTagEntity>

    @Query(
        "SELECT * FROM following_artist_tag_table " +
            "WHERE ownerUid = :ownerUid AND artistId IN (:artistIds) " +
            "ORDER BY workCount DESC, tagName ASC",
    )
    fun findTagsForArtists(ownerUid: Long, artistIds: List<Long>): List<FollowingArtistTagEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertTags(tags: List<FollowingArtistTagEntity>)

    @Query("DELETE FROM following_artist_tag_table WHERE ownerUid = :ownerUid AND artistId = :artistId")
    fun deleteTagsOfArtist(ownerUid: Long, artistId: Long)

    @Query("DELETE FROM following_artist_profile_table WHERE ownerUid = :ownerUid AND artistId = :artistId")
    fun deleteProfileOfArtist(ownerUid: Long, artistId: Long)

    @Transaction
    fun deleteArtist(ownerUid: Long, artistId: Long) {
        deleteProfileOfArtist(ownerUid, artistId)
        deleteTagsOfArtist(ownerUid, artistId)
    }

    @Transaction
    fun upsertProfilesAndTags(
        profiles: List<FollowingArtistProfileEntity>,
        tags: List<FollowingArtistTagEntity>,
    ) {
        if (profiles.isNotEmpty()) upsertProfiles(profiles)
        if (tags.isNotEmpty()) upsertTags(tags)
    }

    @Query("DELETE FROM following_artist_profile_table WHERE ownerUid = :ownerUid")
    fun deleteOwnerProfiles(ownerUid: Long)

    @Query("DELETE FROM following_artist_tag_table WHERE ownerUid = :ownerUid")
    fun deleteOwnerTags(ownerUid: Long)

    @Transaction
    fun purgeOwner(ownerUid: Long) {
        deleteOwnerProfiles(ownerUid)
        deleteOwnerTags(ownerUid)
    }

    /** 清理已不在本地关注镜像中的过期画师缓存（子查询不撞 SQLite 999 绑定上限）。 */
    @Query(
        "DELETE FROM following_artist_profile_table " +
            "WHERE ownerUid = :ownerUid AND artistId NOT IN " +
            "(SELECT targetId FROM bookmark_mirror_table WHERE shelfKey IN (:publicKey, :privateKey))",
    )
    fun pruneUnfollowedProfiles(ownerUid: Long, publicKey: String, privateKey: String): Int

    @Query(
        "DELETE FROM following_artist_tag_table " +
            "WHERE ownerUid = :ownerUid AND artistId NOT IN " +
            "(SELECT targetId FROM bookmark_mirror_table WHERE shelfKey IN (:publicKey, :privateKey))",
    )
    fun pruneUnfollowedTags(ownerUid: Long, publicKey: String, privateKey: String): Int

    @Transaction
    fun pruneUnfollowed(ownerUid: Long, publicKey: String, privateKey: String) {
        pruneUnfollowedProfiles(ownerUid, publicKey, privateKey)
        pruneUnfollowedTags(ownerUid, publicKey, privateKey)
    }

    @Query(
        "SELECT COUNT(*) AS totalProfiles, " +
            "COALESCE(SUM(CASE WHEN comment != '' THEN 1 ELSE 0 END), 0) AS withBioCount, " +
            "COALESCE(SUM(CASE WHEN hasFullTags = 1 THEN 1 ELSE 0 END), 0) AS withFullTagsCount " +
            "FROM following_artist_profile_table WHERE ownerUid = :ownerUid",
    )
    fun observeCoverage(ownerUid: Long): Flow<FollowingArtistCacheCoverage>

    @Query(
        "SELECT COUNT(*) AS totalProfiles, " +
            "COALESCE(SUM(CASE WHEN comment != '' THEN 1 ELSE 0 END), 0) AS withBioCount, " +
            "COALESCE(SUM(CASE WHEN hasFullTags = 1 THEN 1 ELSE 0 END), 0) AS withFullTagsCount " +
            "FROM following_artist_profile_table WHERE ownerUid = :ownerUid",
    )
    fun readCoverage(ownerUid: Long): FollowingArtistCacheCoverage
}
