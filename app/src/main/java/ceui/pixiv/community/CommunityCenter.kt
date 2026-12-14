package ceui.pixiv.community

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ceui.lisa.BuildConfig
import ceui.pixiv.session.SessionManager
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.function.IntConsumer
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

data class CommunityFollowChange(
    val viewerUid: Long,
    val targetUid: Long,
    val following: Boolean,
    val followerCount: Int? = null,
    val followedBy: Boolean? = null,
)

/**
 * Process-wide source of truth for Shaft community interaction unread counts and community follow
 * states. Scoped to the active Pixiv account UID; switching accounts or logging out clears state
 * immediately so foreign notifications or follow states never bleed across accounts.
 */
@Singleton
class CommunityCenter @Inject constructor(
    private val communityApiProvider: Provider<CommunityApi>,
    private val communityPlazaApiProvider: Provider<CommunityPlazaApi>,
    private val sessionManager: SessionManager,
) {
    private val unreadMutex = Mutex()
    private val followMutex = Mutex()
    private val userCommunityCacheLock = Any()
    private val pendingReadWritesLock = Any()
    private val pendingReadWritesByUid = HashMap<Long, Int>()

    private val writeExceptionHandler = CoroutineExceptionHandler { _, error ->
        Timber.w(error, "CommunityCenter background write failed")
    }
    internal var writeScope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO + writeExceptionHandler)

    private fun hasPendingReadWrites(uid: Long): Boolean =
        synchronized(pendingReadWritesLock) { (pendingReadWritesByUid[uid] ?: 0) > 0 }

    private fun incrementPendingReadWrites(uid: Long) {
        synchronized(pendingReadWritesLock) {
            pendingReadWritesByUid[uid] = (pendingReadWritesByUid[uid] ?: 0) + 1
        }
    }

    private fun decrementPendingReadWrites(uid: Long) {
        synchronized(pendingReadWritesLock) {
            val next = (pendingReadWritesByUid[uid] ?: 0) - 1
            if (next <= 0) pendingReadWritesByUid.remove(uid) else pendingReadWritesByUid[uid] = next
        }
    }

    private data class CachedUserCommunity(
        val summary: UserCommunitySummary,
        val fetchedAt: Long,
    )

    private var userCommunityCacheOwnerUid: Long = 0L
    private val userCommunityCache = LinkedHashMap<Long, CachedUserCommunity>(16, 0.75f, true)

    @Volatile
    private var ownerUid: Long = 0L

    @Volatile
    private var lastUnreadFetchedAt: Long = 0L

    private val _unread = MutableStateFlow(CommunityUnreadSummary.EMPTY)
    val unread: StateFlow<CommunityUnreadSummary> = _unread.asStateFlow()

    private val _followStates = MutableStateFlow<Map<Long, Boolean>>(emptyMap())
    val followStates: StateFlow<Map<Long, Boolean>> = _followStates.asStateFlow()

    private val _followChanges = MutableSharedFlow<CommunityFollowChange>(extraBufferCapacity = 16)
    val followChanges: SharedFlow<CommunityFollowChange> = _followChanges.asSharedFlow()

    private val _followRevision = MutableStateFlow(0L)
    val followRevision: StateFlow<Long> = _followRevision.asStateFlow()

    private val unreadVersion = AtomicLong(0L)
    private val _unreadRevision = MutableStateFlow(0L)
    val unreadRevision: StateFlow<Long> = _unreadRevision.asStateFlow()

    private fun bumpUnreadVersion(): Long {
        val next = unreadVersion.incrementAndGet()
        _unreadRevision.value = next
        return next
    }

    internal var isLiteOverride: Boolean? = null
    internal var clock: () -> Long = System::currentTimeMillis

    private val isCommunityEnabled: Boolean
        get() = !(isLiteOverride ?: BuildConfig.IS_LITE)

    fun currentViewerUid(): Long = sessionManager.loggedInUid

    fun syncAccountScope(): Long {
        val uid = currentViewerUid()
        if (uid != ownerUid) {
            ownerUid = uid
            lastUnreadFetchedAt = 0L
            bumpUnreadVersion()
            _unread.value = CommunityUnreadSummary.EMPTY
            _followStates.value = emptyMap()
            _followRevision.value = _followRevision.value + 1L
            synchronized(userCommunityCacheLock) {
                userCommunityCacheOwnerUid = uid
                userCommunityCache.clear()
            }
        }
        return uid
    }

    fun formatBadgeText(count: Int = unread.value.unreadCount): String? = when {
        count <= 0 -> null
        count > 99 -> "99+"
        else -> count.toString()
    }

    fun isFollowingCached(targetUid: Long): Boolean? {
        syncAccountScope()
        return _followStates.value[targetUid]
    }

    fun seedFollowState(targetUid: Long, following: Boolean, viewerUid: Long = currentViewerUid()) {
        if (viewerUid <= 0L || targetUid <= 0L || viewerUid == targetUid) return
        if (syncAccountScope() != viewerUid) return
        _followStates.update { current ->
            if (current[targetUid] == following) current else current + (targetUid to following)
        }
    }

    fun seedFollowStates(entries: Map<Long, Boolean>, viewerUid: Long = currentViewerUid()) {
        if (viewerUid <= 0L || entries.isEmpty()) return
        if (syncAccountScope() != viewerUid) return
        _followStates.update { current ->
            var next = current
            for ((uid, following) in entries) {
                if (uid > 0L && uid != viewerUid && next[uid] != following) {
                    next = next + (uid to following)
                }
            }
            next
        }
    }

    suspend fun refreshUnread(force: Boolean = false): CommunityUnreadSummary? {
        if (!isCommunityEnabled) return null
        val uid = syncAccountScope()
        if (uid <= 0L) return null
        if (hasPendingReadWrites(uid)) return _unread.value
        val now = clock()
        if (!force && lastUnreadFetchedAt > 0L && now - lastUnreadFetchedAt < UNREAD_POLL_MIN_INTERVAL_MS) {
            return _unread.value
        }
        return unreadMutex.withLock {
            val lockedUid = syncAccountScope()
            if (lockedUid <= 0L) return@withLock null
            if (hasPendingReadWrites(lockedUid)) return@withLock _unread.value
            val lockedNow = clock()
            if (!force && lastUnreadFetchedAt > 0L && lockedNow - lastUnreadFetchedAt < UNREAD_POLL_MIN_INTERVAL_MS) {
                return@withLock _unread.value
            }
            val startRev = unreadVersion.get()
            val resp = try {
                communityApiProvider.get().unreadNotifications()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@withLock null
            }
            if (currentViewerUid() != lockedUid) return@withLock null
            if (!resp.isSuccessful) return@withLock null
            val body = resp.body() ?: return@withLock null
            if (unreadVersion.get() != startRev || hasPendingReadWrites(lockedUid)) {
                return@withLock _unread.value
            }
            lastUnreadFetchedAt = clock()
            _unread.value = body
            body
        }
    }

    suspend fun loadNotifications(
        category: String = CommunityUnreadSummary.CATEGORY_ALL,
        cursor: String? = null,
        limit: Int = 20,
    ): CommunityNotificationPage {
        val uid = syncAccountScope()
        if (!isCommunityEnabled || uid <= 0L) throw IOException("community_unavailable")
        val startRev = unreadVersion.get()
        val resp = communityApiProvider.get().notifications(category = category, cursor = cursor, limit = limit)
        if (currentViewerUid() != uid) throw CancellationException("account_changed")
        if (!resp.isSuccessful) throw IOException("http_${resp.code()}")
        val page = resp.body() ?: throw IOException("empty_body")
        if (unreadVersion.get() == startRev && !hasPendingReadWrites(uid)) {
            lastUnreadFetchedAt = clock()
            _unread.value = page.toUnreadSummary()
        }
        val followSeeds = buildMap {
            for (item in page.items) {
                if (item.type == "community_follow" && item.actorUid > 0L && item.actorUid != uid) {
                    put(item.actorUid, item.actorFollowing)
                }
            }
        }
        if (followSeeds.isNotEmpty()) seedFollowStates(followSeeds, uid)
        return page
    }

    suspend fun markNotificationsRead(
        ids: List<String>? = null,
        category: String? = null,
    ): CommunityUnreadSummary {
        val uid = syncAccountScope()
        if (!isCommunityEnabled || uid <= 0L) return CommunityUnreadSummary.EMPTY
        incrementPendingReadWrites(uid)
        try {
            val writeRev = bumpUnreadVersion()
            val resp = communityApiProvider.get().markNotificationsRead(
                CommunityMarkReadRequest(category = category, ids = ids),
            )
            if (currentViewerUid() != uid) return CommunityUnreadSummary.EMPTY
            if (!resp.isSuccessful) throw IOException("http_${resp.code()}")
            val summary = resp.body() ?: CommunityUnreadSummary.EMPTY
            if (unreadVersion.compareAndSet(writeRev, writeRev + 1L)) {
                _unreadRevision.value = writeRev + 1L
                lastUnreadFetchedAt = clock()
                _unread.value = summary
            }
            return summary
        } finally {
            decrementPendingReadWrites(uid)
        }
    }

    /**
     * Optimistically clears the local unread count synchronously and persists the read receipt on
     * [writeScope] so navigating back immediately never cancels the HTTP call or resurrects stale
     * badges via a concurrent [refreshUnread]. If the request fails and no newer unread mutation
     * superseded it, rolls back the optimistic count and clears the poll throttle.
     */
    fun markNotificationsReadDurable(
        ids: List<String>? = null,
        category: String? = null,
        optimisticCountsByCategory: Map<String, Int>? = null,
    ): Deferred<Boolean> {
        val uid = syncAccountScope()
        if (!isCommunityEnabled || uid <= 0L) return CompletableDeferred(false)
        if (category == null && ids.isNullOrEmpty()) return CompletableDeferred(false)

        var previousSummary = _unread.value
        _unread.update { cur ->
            previousSummary = cur
            computeOptimisticUnread(
                cur = cur,
                category = category,
                idsCount = ids?.size ?: 0,
                optimisticCountsByCategory = optimisticCountsByCategory,
            )
        }
        val writeRev = bumpUnreadVersion()
        lastUnreadFetchedAt = clock()
        incrementPendingReadWrites(uid)
        val released = AtomicBoolean(false)
        fun releasePendingWrite() {
            if (released.compareAndSet(false, true)) {
                decrementPendingReadWrites(uid)
            }
        }
        fun rollbackIfStillLatest() {
            if (currentViewerUid() == uid && unreadVersion.compareAndSet(writeRev, writeRev + 1L)) {
                _unreadRevision.value = writeRev + 1L
                lastUnreadFetchedAt = 0L
                _unread.value = previousSummary
            }
        }

        val deferred = try {
            writeScope.async {
                var ok = false
                try {
                    if (currentViewerUid() == uid) {
                        val resp = communityApiProvider.get().markNotificationsRead(
                            CommunityMarkReadRequest(category = category, ids = ids),
                        )
                        if (currentViewerUid() == uid && resp.isSuccessful) {
                            val summary = resp.body() ?: CommunityUnreadSummary.EMPTY
                            if (unreadVersion.compareAndSet(writeRev, writeRev + 1L)) {
                                _unreadRevision.value = writeRev + 1L
                                lastUnreadFetchedAt = clock()
                                _unread.value = summary
                            }
                            ok = true
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e, "CommunityCenter markNotificationsReadDurable failed")
                } finally {
                    if (!ok) rollbackIfStillLatest()
                    releasePendingWrite()
                }
                ok
            }
        } catch (t: Throwable) {
            rollbackIfStillLatest()
            releasePendingWrite()
            throw t
        }
        deferred.invokeOnCompletion { cause ->
            if (cause != null) rollbackIfStillLatest()
            releasePendingWrite()
        }
        return deferred
    }

    private fun computeOptimisticUnread(
        cur: CommunityUnreadSummary,
        category: String?,
        idsCount: Int,
        optimisticCountsByCategory: Map<String, Int>?,
    ): CommunityUnreadSummary {
        if (category != null) {
            val nextCat = when (category) {
                CommunityUnreadSummary.CATEGORY_ALL -> CommunityUnreadByCategory()
                CommunityUnreadSummary.CATEGORY_REPLY -> cur.byCategory.copy(reply = 0)
                CommunityUnreadSummary.CATEGORY_LIKE -> cur.byCategory.copy(like = 0)
                CommunityUnreadSummary.CATEGORY_ARTLIST -> cur.byCategory.copy(artlist = 0)
                CommunityUnreadSummary.CATEGORY_FOLLOW -> cur.byCategory.copy(follow = 0)
                else -> cur.byCategory
            }
            val total = nextCat.reply + nextCat.like + nextCat.artlist + nextCat.follow
            return cur.copy(unreadCount = total, byCategory = nextCat)
        }
        if (!optimisticCountsByCategory.isNullOrEmpty()) {
            val replyDec = (optimisticCountsByCategory[CommunityUnreadSummary.CATEGORY_REPLY] ?: 0).coerceAtLeast(0)
            val likeDec = (optimisticCountsByCategory[CommunityUnreadSummary.CATEGORY_LIKE] ?: 0).coerceAtLeast(0)
            val artlistDec = (optimisticCountsByCategory[CommunityUnreadSummary.CATEGORY_ARTLIST] ?: 0).coerceAtLeast(0)
            val followDec = (optimisticCountsByCategory[CommunityUnreadSummary.CATEGORY_FOLLOW] ?: 0).coerceAtLeast(0)
            val nextCat = cur.byCategory.copy(
                reply = (cur.byCategory.reply - replyDec).coerceAtLeast(0),
                like = (cur.byCategory.like - likeDec).coerceAtLeast(0),
                artlist = (cur.byCategory.artlist - artlistDec).coerceAtLeast(0),
                follow = (cur.byCategory.follow - followDec).coerceAtLeast(0),
            )
            val knownSum = replyDec + likeDec + artlistDec + followDec
            val unknownDec = (idsCount - knownSum).coerceAtLeast(0)
            val total = (nextCat.reply + nextCat.like + nextCat.artlist + nextCat.follow - unknownDec).coerceAtLeast(0)
            return cur.copy(unreadCount = total, byCategory = nextCat)
        }
        if (idsCount > 0) {
            return cur.copy(unreadCount = (cur.unreadCount - idsCount).coerceAtLeast(0))
        }
        return cur
    }

    fun applyOptimisticUnreadDecrement(category: String, count: Int = 1) {
        if (count <= 0) return
        var decremented = false
        _unread.update { cur ->
            val dec = count.coerceAtMost(cur.countFor(category))
            if (dec <= 0) return@update cur
            decremented = true
            val nextCat = when (category) {
                CommunityUnreadSummary.CATEGORY_REPLY ->
                    cur.byCategory.copy(reply = (cur.byCategory.reply - dec).coerceAtLeast(0))
                CommunityUnreadSummary.CATEGORY_LIKE ->
                    cur.byCategory.copy(like = (cur.byCategory.like - dec).coerceAtLeast(0))
                CommunityUnreadSummary.CATEGORY_ARTLIST ->
                    cur.byCategory.copy(artlist = (cur.byCategory.artlist - dec).coerceAtLeast(0))
                CommunityUnreadSummary.CATEGORY_FOLLOW ->
                    cur.byCategory.copy(follow = (cur.byCategory.follow - dec).coerceAtLeast(0))
                else -> CommunityUnreadByCategory()
            }
            val total = nextCat.reply + nextCat.like + nextCat.artlist + nextCat.follow
            cur.copy(unreadCount = total, byCategory = nextCat)
        }
        if (decremented) bumpUnreadVersion()
    }

    fun cachedUserCommunity(targetUid: Long): UserCommunitySummary? {
        if (!isCommunityEnabled || targetUid <= 0L) return null
        val uid = syncAccountScope()
        if (uid <= 0L) return null
        val now = clock()
        return synchronized(userCommunityCacheLock) {
            if (userCommunityCacheOwnerUid != uid) return@synchronized null
            val entry = userCommunityCache[targetUid] ?: return@synchronized null
            if (now - entry.fetchedAt >= USER_COMMUNITY_CACHE_TTL_MS) {
                userCommunityCache.remove(targetUid)
                null
            } else {
                entry.summary
            }
        }
    }

    fun invalidateUserCommunity(targetUid: Long? = null) {
        synchronized(userCommunityCacheLock) {
            if (targetUid == null) {
                userCommunityCache.clear()
            } else {
                userCommunityCache.remove(targetUid)
            }
        }
    }

    suspend fun loadUserCommunity(targetUid: Long, force: Boolean = false): UserCommunitySummary? {
        if (!isCommunityEnabled || targetUid <= 0L) return null
        val uid = syncAccountScope()
        if (uid <= 0L) return null
        if (!force) {
            cachedUserCommunity(targetUid)?.let { return it }
        }
        val startFollowRev = _followRevision.value
        val resp = try {
            communityApiProvider.get().userCommunity(targetUid)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        if (currentViewerUid() != uid || !resp.isSuccessful) return null
        val summary = resp.body() ?: return null
        val followUnchanged = _followRevision.value == startFollowRev
        if (!summary.degraded && followUnchanged) {
            if (targetUid != uid) {
                seedFollowState(targetUid, summary.following, uid)
            }
            val fetchedAt = clock()
            synchronized(userCommunityCacheLock) {
                if (ownerUid == uid) {
                    if (userCommunityCacheOwnerUid != uid) {
                        userCommunityCache.clear()
                        userCommunityCacheOwnerUid = uid
                    }
                    userCommunityCache[targetUid] = CachedUserCommunity(summary, fetchedAt)
                    while (userCommunityCache.size > MAX_USER_COMMUNITY_CACHE_SIZE) {
                        val oldestKey = userCommunityCache.keys.firstOrNull() ?: break
                        userCommunityCache.remove(oldestKey)
                    }
                }
            }
        }
        return summary
    }

    suspend fun setCommunityFollow(targetUid: Long, follow: Boolean): CommunityFollowResult {
        val uid = syncAccountScope()
        if (!isCommunityEnabled || uid <= 0L || targetUid <= 0L || targetUid == uid) {
            throw IOException("invalid_follow_request")
        }
        return followMutex.withLock {
            val api = communityPlazaApiProvider.get()
            val resp = if (follow) {
                val user = sessionManager.loggedInUser
                val meta = CommunityActorMeta(
                    displayName = user?.name?.takeIf { it.isNotBlank() },
                    avatarUrl = user?.profile_image_urls?.medium?.takeIf { it.isNotBlank() },
                )
                api.follow(targetUid, meta)
            } else {
                api.unfollow(targetUid)
            }
            if (currentViewerUid() != uid) throw CancellationException("account_changed")
            if (!resp.isSuccessful) throw IOException("http_${resp.code()}")
            val result = resp.body() ?: throw IOException("empty_body")
            seedFollowState(targetUid, result.following, uid)
            synchronized(userCommunityCacheLock) {
                if (userCommunityCacheOwnerUid == uid) {
                    userCommunityCache[targetUid]?.let { cached ->
                        userCommunityCache[targetUid] = cached.copy(
                            summary = cached.summary.copy(
                                following = result.following,
                                followedBy = result.followedBy,
                                followerCount = result.followerCount,
                            ),
                        )
                    }
                    userCommunityCache.remove(uid)
                }
            }
            _followRevision.value = _followRevision.value + 1L
            _followChanges.tryEmit(
                CommunityFollowChange(
                    viewerUid = uid,
                    targetUid = targetUid,
                    following = result.following,
                    followerCount = result.followerCount,
                    followedBy = result.followedBy,
                ),
            )
            result
        }
    }

    suspend fun loadFollows(
        kind: String = CommunityFollowKind.FOLLOWING,
        before: Long? = null,
        limit: Int = 30,
    ): CommunityFollowPage {
        val uid = syncAccountScope()
        if (!isCommunityEnabled || uid <= 0L) throw IOException("community_unavailable")
        val normalizedKind = CommunityFollowKind.normalize(kind)
        val resp = communityPlazaApiProvider.get().follows(
            kind = normalizedKind,
            before = before,
            limit = limit,
        )
        if (currentViewerUid() != uid) throw CancellationException("account_changed")
        if (!resp.isSuccessful) throw IOException("http_${resp.code()}")
        val rawPage = resp.body() ?: throw IOException("empty_body")
        val normalizedItems = rawPage.items.map { entry ->
            entry.copy(
                following = entry.following || normalizedKind == CommunityFollowKind.FOLLOWING,
                followedBy = entry.followedBy || normalizedKind == CommunityFollowKind.FOLLOWERS,
            )
        }
        val followSeeds = buildMap {
            for (entry in normalizedItems) {
                if (entry.uid > 0L && entry.uid != uid) {
                    put(entry.uid, entry.following)
                }
            }
        }
        if (followSeeds.isNotEmpty()) seedFollowStates(followSeeds, uid)
        return rawPage.copy(items = normalizedItems)
    }

    /** Silently syncs community follow when user follows a community-active creator on Pixiv. */
    suspend fun syncFollowQuietly(targetUid: Long) {
        if (!isCommunityEnabled) return
        val uid = syncAccountScope()
        if (uid <= 0L || targetUid <= 0L || targetUid == uid) return
        if (_followStates.value[targetUid] == true) return
        runCatching { setCommunityFollow(targetUid, true) }
    }

    companion object {
        const val UNREAD_POLL_MIN_INTERVAL_MS = 45_000L
        const val USER_COMMUNITY_CACHE_TTL_MS = 60_000L
        private const val MAX_USER_COMMUNITY_CACHE_SIZE = 64
    }
}

/** Java-friendly lifecycle-aware observer for `MainActivity` without introducing LiveData. */
object CommunityUnreadObserver {
    /** High-contrast crimson badge fill (5.38:1 against pure white in both light and dark modes). */
    const val BADGE_RED_COLOR: Int = 0xFFC92A2A.toInt()

    @JvmStatic
    fun bind(
        owner: LifecycleOwner,
        center: CommunityCenter,
        onUnreadCount: IntConsumer,
    ) {
        owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    center.unread.collect { summary ->
                        onUnreadCount.accept(summary.unreadCount)
                    }
                }
                launch {
                    center.refreshUnread(force = false)
                }
            }
        }
    }

    @JvmStatic
    fun refreshNow(owner: LifecycleOwner, center: CommunityCenter) {
        owner.lifecycleScope.launch {
            center.refreshUnread(force = false)
        }
    }
}
