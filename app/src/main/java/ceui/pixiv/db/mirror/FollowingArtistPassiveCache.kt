package ceui.pixiv.db.mirror

import android.content.Context
import ceui.lisa.models.UserDetailResponse
import ceui.pixiv.api.model.UserPreview
import ceui.pixiv.api.model.UserWorkTag
import ceui.pixiv.api.model.WebUserDetail
import ceui.pixiv.db.DbCallTracker
import ceui.pixiv.session.SessionManager
import dagger.Lazy
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * 已关注画师档案的**纯被动旁路缓存**（#1418）。
 *
 * 刻意**不依赖任何网络 API**：本类只能把用户正常浏览画师主页、高级标签搜索或关注镜像翻页时
 * 已经落到手上的响应数据顺手写入本地表，物理上杜绝向 Pixiv 发起任何批量补全请求。
 */
@Singleton
class FollowingArtistPassiveCache @Inject constructor(
    private val profileDaoLazy: Lazy<FollowingArtistProfileDao>,
    private val mirrorDaoLazy: Lazy<BookmarkMirrorDao>,
    private val sessionManager: SessionManager,
) {

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO.limitedParallelism(1) + DbCallTracker.backgroundContextElement() +
            CoroutineExceptionHandler { _, t -> Timber.tag(TAG).w(t, "被动缓存画师档案异常") },
    )

    /** 串行化同步写页与异步主页/标签被动写入，杜绝同画师读-合并-写并发丢失更新。 */
    private val writeLock = Any()

    private val profileDao: FollowingArtistProfileDao get() = profileDaoLazy.get()
    private val mirrorDao: BookmarkMirrorDao get() = mirrorDaoLazy.get()

    /**
     * 关注镜像落页时（已在引擎 IO 线程）同步提炼每个 `UserPreview` 的基础档案与预览标签。
     * 只升不降：不覆盖先前由画师主页沉淀下来的完整简介或全量标签计数。
     */
    fun recordMirroredPreviewsSync(ownerUid: Long, previews: List<UserPreview>, now: Long) {
        if (ownerUid <= 0L || previews.isEmpty()) return
        try {
            synchronized(writeLock) {
                val ids = previews.mapNotNull { it.user?.id?.takeIf { id -> id > 0L } }.distinct()
                if (ids.isEmpty()) return
                val existingProfiles = profileDao.findProfilesByIds(ownerUid, ids).associateBy { it.artistId }
                val existingTagsByArtist = profileDao.findTagsForArtists(ownerUid, ids).groupBy { it.artistId }

                val outProfiles = ArrayList<FollowingArtistProfileEntity>(ids.size)
                val outTags = ArrayList<FollowingArtistTagEntity>()
                for (preview in previews) {
                    val artistId = preview.user?.id ?: continue
                    val existingTags = existingTagsByArtist[artistId].orEmpty().associateBy { it.tagName }
                    val mapped = FollowingArtistProfileMapper.fromUserPreview(
                        ownerUid = ownerUid,
                        preview = preview,
                        existing = existingProfiles[artistId],
                        existingTags = existingTags,
                        now = now,
                    ) ?: continue
                    outProfiles += mapped.first
                    outTags += mapped.second
                }
                profileDao.upsertProfilesAndTags(outProfiles, outTags)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Timber.tag(TAG).w(t, "关注镜像写入画师档案缓存失败")
        }
    }

    /** 用户正常访问画师主页（`/v2/user/detail`）时被动沉淀简介与作品总数。 */
    fun recordUserDetail(response: UserDetailResponse) {
        val user = response.user ?: return
        val artistId = user.id
        val uid = sessionManager.loggedInUid
        if (uid <= 0L || artistId <= 0L || artistId == uid) return
        scope.launch {
            recordUserDetailSync(uid, response)
        }
    }

    internal fun recordUserDetailSync(
        uid: Long,
        response: UserDetailResponse,
        now: Long = System.currentTimeMillis(),
    ) {
        val user = response.user ?: return
        val artistId = user.id
        if (uid <= 0L || artistId <= 0L || artistId == uid) return
        val profileBean = response.profile
        synchronized(writeLock) {
            if (!isFollowedArtist(uid, artistId, user.is_followed)) return@synchronized
            val existing = profileDao.findProfile(uid, artistId)
            val updated = FollowingArtistProfileMapper.mergeUserDetail(
                ownerUid = uid,
                existing = existing,
                user = user,
                illustCount = profileBean?.total_illusts ?: -1,
                mangaCount = profileBean?.total_manga ?: -1,
                novelCount = profileBean?.total_novels ?: -1,
                now = now,
            )
            upsertProfileIfChanged(existing, updated)
        }
    }

    /** 用户正常访问画师主页（`/ajax/user/{id}?full=1`）时被动补充个人简介。 */
    fun recordWebUserDetail(artistId: Long, detail: WebUserDetail) {
        val uid = sessionManager.loggedInUid
        if (uid <= 0L || artistId <= 0L || artistId == uid) return
        scope.launch {
            recordWebUserDetailSync(uid, artistId, detail)
        }
    }

    internal fun recordWebUserDetailSync(
        uid: Long,
        artistId: Long,
        detail: WebUserDetail,
        now: Long = System.currentTimeMillis(),
    ) {
        if (uid <= 0L || artistId <= 0L || artistId == uid) return
        synchronized(writeLock) {
            if (!isFollowedArtist(uid, artistId, detail.isFollowed)) return@synchronized
            val existing = profileDao.findProfile(uid, artistId)
            val mirrorRow = findMirrorUserRow(uid, artistId)
            val fallbackName = mirrorRow?.authorName.orEmpty()
            val resolvedName = detail.name.orEmpty().ifEmpty { fallbackName }
            val merged = FollowingArtistProfileMapper.mergeWebUserDetail(
                ownerUid = uid,
                existing = existing,
                artistId = artistId,
                detail = detail,
                fallbackName = fallbackName,
                fallbackAccount = "",
                now = now,
            )
            val updated = preserveBioSearchAccountIfUnchanged(existing, merged, resolvedName)
            upsertProfileIfChanged(existing, updated)
        }
    }

    /** 用户正常在画师主页打开「高级搜索」时被动沉淀全量作品标签与计数。 */
    fun recordUserWorkTags(artistId: Long, category: String, tags: List<UserWorkTag>) {
        val uid = sessionManager.loggedInUid
        if (uid <= 0L || artistId <= 0L || artistId == uid || tags.isEmpty()) return
        scope.launch {
            recordUserWorkTagsSync(uid, artistId, category, tags)
        }
    }

    internal fun recordUserWorkTagsSync(
        uid: Long,
        artistId: Long,
        category: String,
        tags: List<UserWorkTag>,
        now: Long = System.currentTimeMillis(),
    ) {
        if (uid <= 0L || artistId <= 0L || artistId == uid || tags.isEmpty()) return
        synchronized(writeLock) {
            if (!isFollowedArtist(uid, artistId, followedHint = null)) return@synchronized
            val existing = profileDao.findProfile(uid, artistId)
            val existingTags = profileDao.findTagsOfArtist(uid, artistId).associateBy { it.tagName }
            val mirrorRow = findMirrorUserRow(uid, artistId)
            val (profile, tagRows) = FollowingArtistProfileMapper.mergeUserWorkTags(
                ownerUid = uid,
                existing = existing,
                existingTags = existingTags,
                artistId = artistId,
                category = category,
                tags = tags,
                fallbackName = mirrorRow?.authorName.orEmpty(),
                fallbackAccount = "",
                now = now,
            )
            upsertProfileAndTagsChunked(existing, profile, existingTags, tagRows)
        }
    }

    fun deleteArtistSync(ownerUid: Long, artistId: Long) {
        if (ownerUid <= 0L || artistId <= 0L) return
        runCatching { synchronized(writeLock) { profileDao.deleteArtist(ownerUid, artistId) } }
            .onFailure { Timber.tag(TAG).w(it, "删除已取关画师档案缓存失败") }
    }

    fun pruneUnfollowedSync(ownerUid: Long) {
        if (ownerUid <= 0L) return
        val pub = BookmarkShelf(ownerUid, MirrorContentType.USER, MirrorRestrict.PUBLIC).key
        val priv = BookmarkShelf(ownerUid, MirrorContentType.USER, MirrorRestrict.PRIVATE).key
        runCatching { synchronized(writeLock) { profileDao.pruneUnfollowed(ownerUid, pub, priv) } }
            .onFailure { Timber.tag(TAG).w(it, "清理失联画师档案缓存失败") }
    }

    fun purgeOwnerSync(ownerUid: Long) {
        if (ownerUid <= 0L) return
        runCatching { synchronized(writeLock) { profileDao.purgeOwner(ownerUid) } }
            .onFailure { Timber.tag(TAG).w(it, "清理账号画师档案缓存失败") }
    }

    /** 仅写入实际变化的档案与标签，并在标签数较多时分批提交，避免单次大事务长期占用写锁。 */
    private fun upsertProfileAndTagsChunked(
        existing: FollowingArtistProfileEntity?,
        profile: FollowingArtistProfileEntity,
        existingTags: Map<String, FollowingArtistTagEntity>,
        tagRows: List<FollowingArtistTagEntity>,
    ) {
        val profileChanged = existing == null || profile.copy(updatedAt = existing.updatedAt) != existing
        val changedTags = tagRows.filter { row -> existingTags[row.tagName] != row }
        if (!profileChanged && changedTags.isEmpty()) return
        if (changedTags.size <= TAG_WRITE_BATCH) {
            profileDao.upsertProfilesAndTags(
                if (profileChanged) listOf(profile) else emptyList(),
                changedTags,
            )
            return
        }
        for (chunk in changedTags.chunked(TAG_WRITE_BATCH)) {
            profileDao.upsertTags(chunk)
        }
        if (profileChanged) profileDao.upsertProfile(profile)
    }

    /** 内容字段未变化时跳过写入，减少进出画师主页触发的无意义 SQLite 写锁竞争。 */
    private fun upsertProfileIfChanged(
        existing: FollowingArtistProfileEntity?,
        updated: FollowingArtistProfileEntity,
    ) {
        if (existing != null && updated.copy(updatedAt = existing.updatedAt) == existing) return
        profileDao.upsertProfile(updated)
    }

    /**
     * Web 详情接口不返回画师 `account`。当昵称与简介均未变化时，保留既有 `bioSearchText` 中的
     * `account` 片段，防止 `recordWebUserDetail` 与 `recordUserDetail` 在每次进入画师页时
     * 互相覆盖 `bioSearchText` 导致无变更跳过失效及按账号检索退化。
     */
    private fun preserveBioSearchAccountIfUnchanged(
        existing: FollowingArtistProfileEntity?,
        updated: FollowingArtistProfileEntity,
        resolvedName: String,
    ): FollowingArtistProfileEntity {
        if (existing == null || existing.bioSearchText.isEmpty() || updated.comment != existing.comment) {
            return updated
        }
        if (existing.bioSearchText == updated.bioSearchText) return updated
        val lowerName = resolvedName.lowercase(Locale.ROOT)
        if (lowerName.isEmpty()) return updated.copy(bioSearchText = existing.bioSearchText)
        val lowerComment = updated.comment.lowercase(Locale.ROOT)
        val withoutComment = if (lowerComment.isEmpty()) {
            existing.bioSearchText
        } else {
            val suffix = " $lowerComment"
            if (!existing.bioSearchText.endsWith(suffix)) return updated
            existing.bioSearchText.removeSuffix(suffix)
        }
        val prefix = "$lowerName "
        if (!withoutComment.startsWith(prefix)) return updated
        val accountPart = withoutComment.removePrefix(prefix)
        if (accountPart.isEmpty() || accountPart.contains(' ')) return updated
        return updated.copy(bioSearchText = existing.bioSearchText)
    }

    private fun isFollowedArtist(ownerUid: Long, artistId: Long, followedHint: Boolean?): Boolean {
        if (followedHint == true) return true
        return findMirrorUserRow(ownerUid, artistId) != null
    }

    private fun findMirrorUserRow(ownerUid: Long, artistId: Long): BookmarkMirrorEntity? {
        val pub = BookmarkShelf(ownerUid, MirrorContentType.USER, MirrorRestrict.PUBLIC).key
        val priv = BookmarkShelf(ownerUid, MirrorContentType.USER, MirrorRestrict.PRIVATE).key
        return mirrorDao.findRow(pub, artistId) ?: mirrorDao.findRow(priv, artistId)
    }

    private companion object {
        const val TAG = "FollowingArtistCache"
        const val TAG_WRITE_BATCH = 200
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface FollowingArtistPassiveCacheEntryPoint {
    fun followingArtistPassiveCache(): FollowingArtistPassiveCache
}

internal fun Context.followingArtistPassiveCacheOrNull(): FollowingArtistPassiveCache? = runCatching {
    EntryPointAccessors.fromApplication(
        applicationContext,
        FollowingArtistPassiveCacheEntryPoint::class.java,
    ).followingArtistPassiveCache()
}.getOrNull()
