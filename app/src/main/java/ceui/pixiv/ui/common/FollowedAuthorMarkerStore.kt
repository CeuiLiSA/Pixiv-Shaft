package ceui.pixiv.ui.common

import android.content.Context
import androidx.room.InvalidationTracker
import ceui.lisa.database.AppDatabase
import ceui.lisa.models.ObjectSpec
import ceui.loxia.User
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.communication.EventSource
import ceui.pixiv.db.mirror.BookmarkMirrorDao
import ceui.pixiv.db.mirror.BookmarkShelf
import ceui.pixiv.db.mirror.MirrorContentType
import ceui.pixiv.db.mirror.MirrorRestrict
import ceui.pixiv.events.ContentReactionChanged
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.session.SessionManager
import dagger.Lazy
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * 作品列表「已关注画师标记」（#1417）的状态解析与实时变更中枢。
 *
 * - 单一真源分层：
 *   1. 当前会话内通过 [ContentReactionChanged.UserFollow] 刚发生过的关注/取关覆写态（按 uid 隔离）；
 *   2. [ObjectPool] 中已被确认过「当前用户视角」的 `User.is_followed`；
 *   3. 当页面数据源可信时，作品条目自身携带的 `author.is_followed`；
 *   4. 本地关注镜像表（`bookmark_mirror_table` 公开+悄悄）的内存快照兜底（用于借号搜索、
 *      第三方榜单、本地收藏库等不带可信 `is_followed` 的列表）。
 * - 绑定热路径**零 IO**：镜像快照只在后台 IO 线程预热与按 Room 表失效通知异步刷新，
 *   刷新完成后递增 [revision] 通知活跃列表用局部 payload 重绘标记。
 */
@Singleton
class FollowedAuthorMarkerStore internal constructor(
    private val isEnabled: () -> Boolean,
    private val isMirrorEnabled: () -> Boolean,
    private val currentUidProvider: () -> Long,
    private val trustedPoolFollowState: (Long) -> Boolean?,
    private val reactionEvents: EventSource<ContentReactionChanged>?,
    private val loadMirrorIds: (Long) -> Collection<Long>,
    private val registerMirrorObserver: ((onInvalidated: () -> Unit) -> Unit)? = null,
    private val scope: CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
            CoroutineExceptionHandler { _, t -> Timber.tag(TAG).w(t, "关注标记中枢后台任务异常") },
    ),
) {

    @Inject
    constructor(
        databaseLazy: Lazy<AppDatabase>,
        mirrorDaoLazy: Lazy<BookmarkMirrorDao>,
        settingsProvider: SettingsProvider,
        sessionManager: SessionManager,
        objectPool: ObjectPool,
        reactionEvents: EventSource<ContentReactionChanged>,
    ) : this(
        isEnabled = { settingsProvider.current()?.isShowFollowedAuthorBadge == true },
        isMirrorEnabled = { settingsProvider.current()?.isBookmarkMirrorEnabled == true },
        currentUidProvider = {
            try {
                sessionManager.loggedInUid
            } catch (_: Throwable) {
                0L
            }
        },
        trustedPoolFollowState = { authorId ->
            if (objectPool.isViewerStateTrusted(authorId, ObjectSpec.KUser)) {
                objectPool.current<User>(authorId)?.is_followed
            } else {
                null
            }
        },
        reactionEvents = reactionEvents,
        loadMirrorIds = { uid ->
            mirrorDaoLazy.get().allMirroredFollowedUserIds(
                BookmarkShelf(uid, MirrorContentType.USER, MirrorRestrict.PUBLIC).key,
                BookmarkShelf(uid, MirrorContentType.USER, MirrorRestrict.PRIVATE).key,
            )
        },
        registerMirrorObserver = { onInvalidated ->
            databaseLazy.get().invalidationTracker.addObserver(
                object : InvalidationTracker.Observer("bookmark_mirror_table") {
                    override fun onInvalidated(tables: Set<String>) = onInvalidated()
                },
            )
        },
    )

    private data class MirrorSnapshot(val ownerUid: Long, val ids: Set<Long>)

    private val started = AtomicBoolean(false)
    private val mirrorObserverRegistered = AtomicBoolean(false)
    private val mirrorRefreshRunning = AtomicBoolean(false)
    private val mirrorRefreshPending = AtomicBoolean(false)

    @Volatile
    private var mirrorSnapshot: MirrorSnapshot? = null

    @Volatile
    private var overrideOwnerUid: Long = 0L
    private val sessionOverrides = ConcurrentHashMap<Long, Boolean>()

    private val revisionCounter = AtomicLong(0L)
    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    /**
     * 幂等启动：订阅进程内关注变更事件，并在开启镜像时异步预热当前账号的关注 ID 集合。
     * 不在构造函数里做 IO 或起协程（遵循 ServicesProvider 廉价构造约定）。
     */
    fun ensureStarted() {
        if (started.compareAndSet(false, true)) {
            reactionEvents?.let { source ->
                scope.launch {
                    source.events.collect { event ->
                        if (event is ContentReactionChanged.UserFollow) {
                            onUserFollowChanged(event.id, event.active)
                        }
                    }
                }
            }
        }
        val uid = currentUid()
        if (uid > 0L) {
            ensureMirrorObserver()
            if (mirrorSnapshot?.ownerUid != uid) {
                scheduleMirrorRefresh(uid)
            }
        }
    }

    /**
     * 判断作者是否应显示「已关注」标记。纯内存 O(1)，零 IO。
     *
     * @param trustAuthorField 为 false 时不信任 [author] 自身携带的 `is_followed`（用于第三方榜单、
     *   本地快照等冻结/他人视角的 bean），只认会话覆写、ObjectPool 可信态与本地关注镜像。
     */
    fun isFollowedAuthor(author: User?, trustAuthorField: Boolean): Boolean {
        if (!isEnabled()) return false
        if (!started.get()) ensureStarted()
        val authorId = author?.id ?: return false
        val uid = currentUid()
        if (authorId <= 0L || uid <= 0L || authorId == uid) return false

        // 切号后立即清理上一账号的会话覆写与镜像快照
        syncActiveOwner(uid)

        // 1. 当前会话内刚做过的关注/取关动作
        sessionOverrides[authorId]?.let { return it }

        // 2. ObjectPool 中已确认为当前用户视角的权威态
        trustedPoolFollowState(authorId)?.let { return it }

        // 3. 来源可信时采用条目自带字段
        if (trustAuthorField && author.is_followed != null) {
            return author.is_followed == true
        }

        // 4. 本地关注镜像内存快照兜底
        val snapshot = mirrorSnapshot
        if (snapshot != null && snapshot.ownerUid == uid) {
            return authorId in snapshot.ids
        }
        if (isMirrorEnabled()) {
            ensureMirrorObserver()
            scheduleMirrorRefresh(uid)
        }
        return false
    }

    internal fun onUserFollowChanged(userId: Long, followed: Boolean) {
        val uid = currentUid()
        if (uid <= 0L || userId <= 0L) return
        syncActiveOwner(uid)
        val previous = sessionOverrides.put(userId, followed)
        if (previous != followed) {
            bumpRevision()
        }
    }

    private fun currentUid(): Long = currentUidProvider()

    private fun syncActiveOwner(uid: Long) {
        if (overrideOwnerUid != uid) {
            synchronized(this) {
                if (overrideOwnerUid != uid) {
                    sessionOverrides.clear()
                    overrideOwnerUid = uid
                }
            }
        }
    }

    private fun ensureMirrorObserver() {
        if (registerMirrorObserver == null) return
        if (!isMirrorEnabled()) return
        if (mirrorObserverRegistered.compareAndSet(false, true)) {
            scope.launch {
                try {
                    registerMirrorObserver.invoke {
                        val uid = currentUid()
                        if (uid > 0L) scheduleMirrorRefresh(uid)
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    mirrorObserverRegistered.set(false)
                    Timber.tag(TAG).w(t, "注册关注镜像监听失败")
                }
            }
        }
    }

    private fun scheduleMirrorRefresh(uid: Long) {
        if (uid <= 0L) return
        if (!isMirrorEnabled()) return
        mirrorRefreshPending.set(true)
        if (!mirrorRefreshRunning.compareAndSet(false, true)) return
        scope.launch {
            try {
                while (mirrorRefreshPending.getAndSet(false)) {
                    val activeUid = currentUid()
                    if (activeUid <= 0L) break
                    val loaded = loadMirrorIds(activeUid).toHashSet()
                    val prev = mirrorSnapshot
                    val changed = prev == null || prev.ownerUid != activeUid || prev.ids != loaded
                    mirrorSnapshot = MirrorSnapshot(activeUid, loaded)
                    if (changed) {
                        bumpRevision()
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.tag(TAG).w(t, "异步刷新关注作者镜像快照失败")
            } finally {
                mirrorRefreshRunning.set(false)
                if (mirrorRefreshPending.get() && currentUid() > 0L) {
                    scheduleMirrorRefresh(currentUid())
                }
            }
        }
    }

    private fun bumpRevision() {
        _revision.value = revisionCounter.incrementAndGet()
    }

    private companion object {
        const val TAG = "FollowedAuthorMarker"
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface FollowedAuthorMarkerEntryPoint {
    fun followedAuthorMarkerStore(): FollowedAuthorMarkerStore
}

internal fun Context.followedAuthorMarkerStoreOrNull(): FollowedAuthorMarkerStore? = runCatching {
    EntryPointAccessors.fromApplication(
        applicationContext,
        FollowedAuthorMarkerEntryPoint::class.java,
    ).followedAuthorMarkerStore()
}.getOrNull()
