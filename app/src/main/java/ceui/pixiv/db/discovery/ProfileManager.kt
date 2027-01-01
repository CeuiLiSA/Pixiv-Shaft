package ceui.pixiv.db.discovery

import android.content.Context
import ceui.lisa.database.AppDatabase
import ceui.pixiv.api.Client
import ceui.pixiv.api.model.Illust
import ceui.pixiv.communication.EventPublisher
import ceui.pixiv.db.HistoryRecord
import ceui.pixiv.db.LocalHistoryMetadata
import ceui.pixiv.db.RecordType
import ceui.pixiv.download.DownloadMetadata
import ceui.pixiv.events.DiscoveryProfileReady
import ceui.pixiv.events.appEventBusOrNull
import ceui.pixiv.session.SessionManager
import ceui.pixiv.session.historyAccountUids
import com.google.gson.Gson
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.CopyOnWriteArrayList
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.exp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * 发现页用户画像。进程级一份，由 Hilt 以 @Singleton 构造、经
 * [ceui.pixiv.services.ServicesProvider.profileManager] 取用；构造不做任何 IO。
 *
 * 不认识 [DiscoveryPool]：画像变化只通过 [addOnProfileChanged] 往外报，
 * 候选池自己订阅去重打分，避免两者互相引用。
 */
@Singleton
class ProfileManager internal constructor(
    app: Context,
    private val readyPublisherProvider: () -> EventPublisher<DiscoveryProfileReady>?,
    private val downloadMetadata: DownloadMetadata?,
    private val gson: Gson,
    private val restoreHistory: (List<HistoryRecord>) -> List<HistoryRecord> = { it },
    private val currentUid: () -> Long = { SessionManager.loggedInUid },
    private val accountUids: Flow<Long> = emptyFlow(),
) {
    @Inject
    constructor(
        @ApplicationContext app: Context,
        readyPublisher: EventPublisher<DiscoveryProfileReady>,
        downloadMetadata: DownloadMetadata,
        gson: Gson,
        historyMetadata: LocalHistoryMetadata,
        sessionManager: SessionManager,
    ) : this(
        app,
        { readyPublisher },
        downloadMetadata,
        gson,
        historyMetadata::restore,
        { sessionManager.loggedInUid },
        sessionManager.loggedInAccount.historyAccountUids(),
    )

    internal constructor(
        app: Context,
        currentUid: () -> Long = { SessionManager.loggedInUid },
        accountUids: Flow<Long> = emptyFlow(),
    ) : this(
        app,
        { app.appEventBusOrNull()?.discoveryProfileReadyPublisher },
        null,
        Gson(),
        currentUid = currentUid,
        accountUids = accountUids,
    )

    private val app: Context = app.applicationContext

    companion object {
        private const val TAG = "Discovery/Profile"
        private const val FOLLOW_WEIGHT = 4f
        private const val PAGE_SIZE = 100
    }

    /** 画像变化回调。参数是建议的防抖毫秒数：0 = 立即，>0 = 高频操作（收藏）合并执行。 */
    fun interface OnProfileChanged {
        fun onProfileChanged(debounceMs: Long)
    }

    private val listeners = CopyOnWriteArrayList<OnProfileChanged>()

    fun addOnProfileChanged(listener: OnProfileChanged) {
        listeners.add(listener)
    }

    private fun notifyChanged(debounceMs: Long) {
        listeners.forEach { it.onProfileChanged(debounceMs) }
    }

    private data class AccountProfile(val uid: Long, val profile: UserProfile)

    @Volatile
    private var cachedProfile: AccountProfile? = null

    // 切号只会重启 Activity。即使账号流的通知还没被处理，读者也不能借到旧账号的画像。
    fun cached(uid: Long = currentUid()): UserProfile? =
        cachedProfile?.takeIf { it.uid == uid && uid == currentUid() }?.profile

    fun start() {
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch { observeAccounts() }
    }

    internal suspend fun observeAccounts(build: suspend (Long) -> UserProfile? = ::buildProfile) {
        accountUids.onStart { emit(currentUid()) }.distinctUntilChanged().collectLatest { uid ->
            synchronized(this) { cachedProfile = null }
            val profile = try {
                withContext(Dispatchers.IO) { build(uid) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Timber.e(error, "$TAG buildProfile failed")
                return@collectLatest
            }
            currentCoroutineContext().ensureActive()
            if (uid != currentUid()) return@collectLatest
            synchronized(this) { cachedProfile = profile?.let { AccountProfile(uid, it) } }
            broadcastReady()
            if (profile != null) notifyChanged(debounceMs = 0L)
        }
    }

    @Synchronized
    fun onFollowUser(userId: Long) {
        val uid = currentUid()
        val profile = cached(uid) ?: return
        val newAuthorScores = profile.authorScores.toMutableMap()
        newAuthorScores[userId] = (newAuthorScores[userId] ?: 0f) + FOLLOW_WEIGHT
        cachedProfile = AccountProfile(uid, profile.copy(authorScores = newAuthorScores))
        Timber.d("$TAG onFollowUser userId=$userId, newScore=%.2f", newAuthorScores[userId])
    }

    @Synchronized
    fun onUnfollowUser(userId: Long) {
        val uid = currentUid()
        val profile = cached(uid) ?: return
        val newAuthorScores = profile.authorScores.toMutableMap()
        newAuthorScores[userId] = ((newAuthorScores[userId] ?: 0f) - FOLLOW_WEIGHT).coerceAtLeast(0f)
        if (newAuthorScores[userId] == 0f) newAuthorScores.remove(userId)
        cachedProfile = AccountProfile(uid, profile.copy(authorScores = newAuthorScores))
        Timber.d("$TAG onUnfollowUser userId=$userId")
    }

    /**
     * 收藏作品时实时更新画像：提升该画师亲和度 + 强化匹配标签的偏好分。
     * 让收藏行为立刻影响后续推荐，形成正反馈循环。
     */
    @Synchronized
    fun onBookmarkIllust(illust: Illust) {
        val uid = currentUid()
        val profile = cached(uid) ?: return
        val userId = illust.user?.id ?: 0L

        val newAuthorScores = profile.authorScores.toMutableMap()
        if (userId > 0) {
            newAuthorScores[userId] = (newAuthorScores[userId] ?: 0f) + 1.5f
        }

        val newTagScores = profile.tagScores.toMutableMap()
        illust.tags?.forEach { tag ->
            val name = tag.name ?: return@forEach
            val current = newTagScores[name]
            if (current != null) {
                // 已知偏好标签：适度强化
                newTagScores[name] = current + 0.4f
            } else if (name !in profile.avoidedTags) {
                // 新标签：保守初始化（低于 lift>1.5 构建门槛），需多次收藏才能成为稳定偏好
                // 避免通用标签（女の子、イラスト等）通过单次收藏快速膨胀
                newTagScores[name] = 1.3f
            }
        }

        cachedProfile = AccountProfile(uid, profile.copy(authorScores = newAuthorScores, tagScores = newTagScores))
        Timber.d("$TAG onBookmarkIllust illustId=${illust.id}, author=$userId")
        notifyChanged(debounceMs = 2000L)
    }

    private suspend fun buildProfile(myUserId: Long): UserProfile? {
        val startTime = System.currentTimeMillis()
        Timber.d("$TAG buildProfile >>> started")

        val db = AppDatabase.getAppDatabase(app)

        // ====== 1. 读取本地数据源（只取最近的，够算画像就行）======
        // 每批 100 条，避免大 JSON 字段撑爆 CursorWindow (2MB)
        val downloads = paginate(500) { limit, offset -> db.downloadDao().getAll(limit, offset) }
        Timber.d("$TAG buildProfile downloads=${downloads.size}")

        val bookmarks = paginate(500) { limit, offset -> db.downloadDao().getFeatureList(limit, offset) }
        Timber.d("$TAG buildProfile bookmarks=${bookmarks.size}")

        val viewHistoryLegacy = paginate(500) { limit, offset ->
            db.downloadDao().getViewHistoryByType(0, limit, offset)
        }
        Timber.d("$TAG buildProfile viewHistory(legacy)=${viewHistoryLegacy.size}")

        val viewHistoryNew = try {
            paginate(500) { limit, offset ->
                restoreHistory(db.localHistoryDao().recentViewedArt(myUserId, limit, offset))
            }
        } catch (e: Exception) {
            Timber.w(e, "$TAG buildProfile failed to read new view history")
            emptyList()
        }
        Timber.d("$TAG buildProfile viewHistory(new)=${viewHistoryNew.size}")

        val muteTags = db.searchDao().allMutedTags
        val muteUsers = db.searchDao().getMutedUser(1000, 0)
        Timber.d("$TAG buildProfile muteTags=${muteTags.size}, muteUsers=${muteUsers.size}")

        val blockedUserIds = try {
            db.generalDao().getAllIdsByRecordType(RecordType.BLOCK_USER)
        } catch (e: Exception) {
            emptyList()
        }

        // ====== 1.5 远程补充：收藏列表 + 关注列表 ======
        val remoteBookmarks = mutableListOf<Illust>()
        val remoteFollowedAuthorIds = mutableListOf<Long>()

        if (myUserId > 0) {
            try {
                Timber.d("$TAG buildProfile fetching remote bookmarks userId=$myUserId")
                val resp = Client.appApi.getUserLikeIllust(myUserId, "public")
                resp.illusts?.let { remoteBookmarks.addAll(it) }
                Timber.d("$TAG buildProfile remote bookmarks=${remoteBookmarks.size}")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Timber.w(e, "$TAG buildProfile remote bookmarks failed")
            }

            try {
                Timber.d("$TAG buildProfile fetching remote following userId=$myUserId")
                val resp = Client.appApi.getFollowUser(myUserId, "public")
                resp.list?.forEach { preview ->
                    val uid = preview.user?.id ?: return@forEach
                    if (uid > 0) remoteFollowedAuthorIds.add(uid)
                }
                Timber.d("$TAG buildProfile remote following=${remoteFollowedAuthorIds.size}")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Timber.w(e, "$TAG buildProfile remote following failed")
            }
        } else {
            Timber.d("$TAG buildProfile skip remote fetch: not logged in")
        }

        // 冷启动检测
        val totalBehavior = downloads.size + bookmarks.size + viewHistoryLegacy.size + viewHistoryNew.size + remoteBookmarks.size
        if (totalBehavior == 0) {
            Timber.d("$TAG buildProfile <<< COLD START: no data at all")
            return null
        }

        // ====== 2. 反序列化，分正面池和全量池 ======
        val likedIllusts = collectProfileDownloads(downloads, downloadMetadata, gson)
        Timber.d("$TAG buildProfile parsed downloads -> liked=${likedIllusts.size}")

        var bookmarkParsed = 0
        for (entity in bookmarks) {
            try {
                val illust = gson.fromJson(entity.illustJson, Illust::class.java) ?: continue
                if (illust.id <= 0) continue
                val existing = likedIllusts[illust.id]
                if (existing != null) {
                    likedIllusts[illust.id] = existing.copy(weight = existing.weight + 3f)
                } else {
                    likedIllusts[illust.id] = LikedRecord(illust, 3f, entity.dateTime)
                }
                bookmarkParsed++
            } catch (e: Exception) { }
        }
        Timber.d("$TAG buildProfile parsed local bookmarks=$bookmarkParsed")

        var remoteBookmarkParsed = 0
        for (illust in remoteBookmarks) {
            if (illust.id <= 0) continue
            val existing = likedIllusts[illust.id]
            if (existing != null) {
                likedIllusts[illust.id] = existing.copy(weight = existing.weight + 3f)
            } else {
                likedIllusts[illust.id] = LikedRecord(illust, 3f, System.currentTimeMillis())
            }
            remoteBookmarkParsed++
        }
        Timber.d("$TAG buildProfile parsed remote bookmarks=$remoteBookmarkParsed (liked total=${likedIllusts.size})")

        val viewedIllusts = mutableMapOf<Long, Illust>()
        for (entity in viewHistoryLegacy) {
            try {
                val illust = gson.fromJson(entity.illustJson, Illust::class.java) ?: continue
                if (illust.id > 0) viewedIllusts[illust.id] = illust
            } catch (_: Exception) {}
        }
        for (entity in viewHistoryNew.asReversed()) {
            try {
                val illust = gson.fromJson(entity.payload, Illust::class.java) ?: continue
                if (illust.id > 0 && illust.id == entity.targetId) viewedIllusts[illust.id] = illust
            } catch (_: Exception) {}
        }
        for ((id, record) in likedIllusts) viewedIllusts.putIfAbsent(id, record.illust)
        Timber.d("$TAG buildProfile viewedPool=${viewedIllusts.size}")

        // ====== 3. 计算 tag lift ======
        val likedTagCount = mutableMapOf<String, Int>()
        val viewedTagCount = mutableMapOf<String, Int>()

        for ((_, record) in likedIllusts) {
            record.illust.tags?.forEach { tag ->
                val name = tag.name ?: return@forEach
                likedTagCount[name] = (likedTagCount[name] ?: 0) + 1
            }
        }
        for ((_, illust) in viewedIllusts) {
            illust.tags?.forEach { tag ->
                val name = tag.name ?: return@forEach
                viewedTagCount[name] = (viewedTagCount[name] ?: 0) + 1
            }
        }

        val totalLiked = likedIllusts.size.toFloat().coerceAtLeast(1f)
        val totalViewed = viewedIllusts.size.toFloat().coerceAtLeast(1f)
        val tagScores = mutableMapOf<String, Float>()
        val avoidedTags = mutableSetOf<String>()

        for ((tag, likedFreq) in likedTagCount) {
            val viewedFreq = viewedTagCount[tag] ?: 1
            val lift = (likedFreq / totalLiked) / (viewedFreq / totalViewed)
            // 至少喜欢过 2 次的标签才作为正向信号，减少低频噪声
            if (likedFreq >= 2 && lift > 1.5f) {
                tagScores[tag] = lift
            } else if (lift < 0.3f && viewedFreq >= 3) {
                avoidedTags.add(tag)
            }
        }
        for ((tag, viewedFreq) in viewedTagCount) {
            if (tag !in likedTagCount && viewedFreq >= 5) avoidedTags.add(tag)
        }

        Timber.d("$TAG buildProfile tagScores=${tagScores.size}, avoidedTags=${avoidedTags.size}")
        tagScores.entries.sortedByDescending { it.value }.take(10).forEach { (tag, lift) ->
            Timber.d("$TAG buildProfile   preferred tag='$tag' lift=%.2f", lift)
        }

        // ====== 4. 画师亲密度 ======
        val authorScores = mutableMapOf<Long, Float>()
        val now = System.currentTimeMillis()
        for ((_, record) in likedIllusts) {
            val userId = record.illust.user?.id ?: continue
            if (userId <= 0) continue
            val decay = recencyDecay(record.timestamp, now)
            authorScores[userId] = (authorScores[userId] ?: 0f) + record.weight * decay
        }
        // 仅浏览过但未喜欢的画师不再给予基础分，避免引入大量噪声稀释正向信号
        for (followedId in remoteFollowedAuthorIds) {
            authorScores[followedId] = (authorScores[followedId] ?: 0f) + FOLLOW_WEIGHT
        }
        val strongAuthors = authorScores.count { it.value >= 3f }
        Timber.d("$TAG buildProfile authorScores=${authorScores.size}, strongAuthors(>=3)=$strongAuthors")
        authorScores.entries.sortedByDescending { it.value }.take(5).forEach { (id, score) ->
            Timber.d("$TAG buildProfile   author id=$id score=%.2f", score)
        }

        // ====== 5. 种子作品（按 tag 分桶 + 兜底补充） ======
        val topTags = tagScores.entries.sortedByDescending { it.value }.take(20)
        val seedIllusts = mutableListOf<Long>()
        val usedIds = mutableSetOf<Long>()
        // 先按 top tag 分桶选
        for ((tagName, _) in topTags) {
            likedIllusts.values
                .filter { it.illust.id !in usedIds && it.illust.tags?.any { t -> t.name == tagName } == true }
                .maxByOrNull { if ((it.illust.total_view ?: 0) > 0) (it.illust.total_bookmarks ?: 0).toFloat() / (it.illust.total_view ?: 0) else 0f }
                ?.let {
                    seedIllusts.add(it.illust.id)
                    usedIds.add(it.illust.id)
                    Timber.d("$TAG buildProfile   seed illust id=${it.illust.id} tag='$tagName'")
                }
        }
        // 如果按 tag 分桶选不够 5 个，从 liked pool 按权重补充
        if (seedIllusts.size < 5) {
            likedIllusts.values
                .filter { it.illust.id !in usedIds }
                .sortedByDescending { it.weight }
                .take(5 - seedIllusts.size)
                .forEach {
                    seedIllusts.add(it.illust.id)
                    usedIds.add(it.illust.id)
                    Timber.d("$TAG buildProfile   seed illust (fallback) id=${it.illust.id} weight=${it.weight}")
                }
        }
        Timber.d("$TAG buildProfile seeds total=${seedIllusts.size}")

        // ====== 6. 种子画师 ======
        val seedAuthors = authorScores.entries.sortedByDescending { it.value }.take(10).map { it.key }

        // ====== 7. 平均收藏率 ======
        val rates = likedIllusts.values.map {
            if ((it.illust.total_view ?: 0) > 0) (it.illust.total_bookmarks ?: 0).toFloat() / (it.illust.total_view ?: 0) else 0f
        }
        val avgBookmarkRate = if (rates.isNotEmpty()) rates.average().toFloat() else 0.05f

        // ====== 8. 负面信号 ======
        val mutedTagNames = mutableSetOf<String>()
        for (entity in muteTags) {
            try {
                val tb = gson.fromJson(entity.tagJson, ceui.lisa.models.TagsBean::class.java)
                tb?.name?.let { mutedTagNames.add(it) }
            } catch (_: Exception) {}
        }
        val mutedAuthorIds = mutableSetOf<Long>()
        for (entity in muteUsers) mutedAuthorIds.add(entity.id.toLong())
        mutedAuthorIds.addAll(blockedUserIds)

        // ====== 9. 组装 ======
        val profile = UserProfile(
            tagScores = tagScores,
            authorScores = authorScores,
            mutedTags = mutedTagNames,
            mutedAuthors = mutedAuthorIds,
            avoidedTags = avoidedTags,
            seedIllusts = seedIllusts,
            seedAuthors = seedAuthors,
            avgBookmarkRate = avgBookmarkRate
        )

        val elapsed = System.currentTimeMillis() - startTime
        Timber.d("$TAG buildProfile <<< DONE in ${elapsed}ms")
        Timber.d("$TAG buildProfile   data: downloads=${downloads.size}, localBookmarks=${bookmarks.size}, remoteBookmarks=${remoteBookmarks.size}, views=${viewHistoryLegacy.size + viewHistoryNew.size}")
        Timber.d("$TAG buildProfile   result: ${tagScores.size} tags, $strongAuthors strong authors, ${seedIllusts.size} seeds")
        Timber.d("$TAG buildProfile   isReady=${profile.isReady()} (tags=${tagScores.size}/8, seeds=${seedIllusts.size}/2, strongAuthors=$strongAuthors/5)")

        return profile
    }

    private fun broadcastReady() {
        try {
            readyPublisherProvider()?.tryPublish(DiscoveryProfileReady)
            Timber.d("$TAG DiscoveryProfileReady event published")
        } catch (e: Exception) {
            Timber.w(e, "$TAG publish DiscoveryProfileReady failed")
        }
    }

    private fun recencyDecay(timestamp: Long, now: Long): Float {
        if (timestamp <= 0) return 0.5f
        val daysAgo = (now - timestamp) / 86_400_000.0
        return if (daysAgo <= 30) {
            1.0f
        } else {
            exp(-0.03 * (daysAgo - 30)).toFloat().coerceAtLeast(0.05f)
        }
    }

    private inline fun <T> paginate(max: Int, query: (limit: Int, offset: Int) -> List<T>): List<T> {
        val result = mutableListOf<T>()
        var offset = 0
        while (result.size < max) {
            val batch = query(PAGE_SIZE, offset)
            if (batch.isEmpty()) break
            result.addAll(batch)
            offset += batch.size
        }
        return result
    }
}
