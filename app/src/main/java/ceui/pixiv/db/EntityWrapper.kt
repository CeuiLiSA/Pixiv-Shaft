package ceui.pixiv.db

import android.content.Context
import androidx.annotation.VisibleForTesting
import ceui.lisa.activities.Shaft
import ceui.lisa.core.JavaAsync
import ceui.lisa.database.AppDatabase
import ceui.loxia.Novel
import ceui.loxia.User
import ceui.pixiv.api.model.Illust
import ceui.pixiv.events.appEventBusOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.concurrent.atomic.AtomicReference


class EntityWrapper @JvmOverloads constructor(
    private val context: Context,
    private val serialDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    exceptionHandler: CoroutineExceptionHandler = defaultExceptionHandler,
    private val watchLater: dagger.Lazy<WatchLaterRepository>? = null,
) {
    // 单一进程级串行 IO 作用域：
    // - SupervisorJob() 隔离单次任务失败，避免连坐取消后续操作；
    // - Dispatchers.IO.limitedParallelism(1) 保证所有异步落库与重读严格按提交顺序 FIFO 串行，
    //   杜绝同对象连续增删并发乱序；
    // - CoroutineExceptionHandler 统一兜底未捕获异常，防止后台 DB 故障直接崩进程。
    private val scope = CoroutineScope(SupervisorJob() + serialDispatcher + exceptionHandler)

    // 这几个 id 集合均为「串行 IO 线程原子替换不可变快照，主线程无锁只读」：
    // 全量重读(initialize / refreshPinnedUsers)直接单次替换引用，彻底消除 clear + addAll 并发读空窗口。
    private val _blockingIllustIds = AtomicReference<Set<Long>>(emptySet())
    private val _blockingUserIds = AtomicReference<Set<Long>>(emptySet())
    private val _blockingNovelIds = AtomicReference<Set<Long>>(emptySet())

    // 稍后再看的插画 id,内存缓存用于长按菜单即时判断「已加入 / 未加入」,避免每次查 DB。
    private val _watchLaterIllustIds = AtomicReference<Set<Long>>(emptySet())
    // 稍后再看的小说 id（与插画各占一个 recordType，见 RecordType.WATCH_LATER_NOVEL 的注释：
    // 插画号段与小说号段会撞，共用 recordType 会在 (id, recordType) 主键上互相覆盖）。
    private val _watchLaterNovelIds = AtomicReference<Set<Long>>(emptySet())
    // 置顶作者的 uid，作者主页「更多」菜单要即时判断摆「置顶」还是「取消置顶」，不能等一次 DB 往返。
    private val _pinnedUserIds = AtomicReference<Set<Long>>(emptySet())

    constructor(context: Context, watchLater: dagger.Lazy<WatchLaterRepository>) :
        this(context, Dispatchers.IO.limitedParallelism(1), defaultExceptionHandler, watchLater)

    fun initialize() {
        scope.launch {
            val dao = AppDatabase.getAppDatabase(context).generalDao()
            val blockingIllusts = dao.getAllIdsByRecordType(RecordType.BLOCK_ILLUST).toImmutableSnapshot()
            val blockingUsers = dao.getAllIdsByRecordType(RecordType.BLOCK_USER).toImmutableSnapshot()
            val blockingNovels = dao.getAllIdsByRecordType(RecordType.BLOCK_NOVEL).toImmutableSnapshot()
            val watchLaterIllusts = dao.getAllIdsByRecordType(RecordType.WATCH_LATER).toImmutableSnapshot()
            val watchLaterNovels = dao.getAllIdsByRecordType(RecordType.WATCH_LATER_NOVEL).toImmutableSnapshot()
            val pinnedUsers = dao.getAllIdsByRecordType(RecordType.PINNED_USER).toImmutableSnapshot()

            _blockingIllustIds.set(blockingIllusts)
            _blockingUserIds.set(blockingUsers)
            _blockingNovelIds.set(blockingNovels)
            _watchLaterIllustIds.set(watchLaterIllusts)
            _watchLaterNovelIds.set(watchLaterNovels)
            _pinnedUserIds.set(pinnedUsers)
        }
    }

    private fun cacheFor(recordType: Int): AtomicReference<Set<Long>>? = when (recordType) {
        RecordType.BLOCK_ILLUST -> _blockingIllustIds
        RecordType.BLOCK_USER -> _blockingUserIds
        RecordType.BLOCK_NOVEL -> _blockingNovelIds
        RecordType.WATCH_LATER -> _watchLaterIllustIds
        RecordType.WATCH_LATER_NOVEL -> _watchLaterNovelIds
        RecordType.PINNED_USER -> _pinnedUserIds
        else -> null
    }

    // 通用插入方法（需在 serialDispatcher 上调用）
    private fun insertEntity(context: Context, entity: GeneralEntity): Boolean {
        return try {
            AppDatabase.getAppDatabase(context).generalDao().insert(entity)
            cacheFor(entity.recordType)?.addId(entity.id)
            Timber.d("EntityWrapper insertEntity done ${entity.id}")
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (ex: Exception) {
            Timber.e(ex, "Error inserting entity: ${entity.id}")
            false
        }
    }

    // 通用删除方法（需在 serialDispatcher 上调用）
    private fun deleteEntity(context: Context, recordType: Int, id: Long): Boolean {
        return try {
            AppDatabase.getAppDatabase(context).generalDao().deleteByRecordTypeAndId(recordType, id)
            cacheFor(recordType)?.removeId(id)
            Timber.d("EntityWrapper deleteEntity done $id")
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (ex: Exception) {
            Timber.e(ex, "Error deleting entity: $id")
            false
        }
    }

    // 插入访问记录
    private fun visit(context: Context, id: Long, entityJson: String, entityType: Int, recordType: Int) {
        scope.launch {
            val entity = GeneralEntity(id, entityJson, entityType, recordType)
            insertEntity(context, entity)
        }
    }

    // 插入或删除块操作
    private fun block(context: Context, id: Long, entityJson: String, entityType: Int, recordType: Int) {
        scope.launch {
            val entity = GeneralEntity(id, entityJson, entityType, recordType)
            insertEntity(context, entity)
        }
    }

    // 调用 `visit` 方法
    fun visitIllust(context: Context, illust: Illust) {
        val json = Shaft.sGson.toJson(illust)
        // local-only: the FragmentHistoryTabs illust/novel tabs read illust_table
        // (legacy Illust), reported separately from PixivOperate. Reporting
        // ceui.pixiv.api.model.Illust here would pollute the remote with the wrong model.
        visit(context, illust.id, json, EntityType.ILLUST, RecordType.VIEW_ILLUST_HISTORY)
    }

    fun visitNovel(context: Context, novel: Novel) {
        val json = Shaft.sGson.toJson(novel)
        visit(context, novel.id, json, EntityType.NOVEL, RecordType.VIEW_NOVEL_HISTORY)
    }

    fun visitUser(context: Context, user: User) {
        browseHistory(context).recordUser(user)
    }

    // 调用 `block` 方法
    fun blockIllust(context: Context, illust: Illust) {
        val json = Shaft.sGson.toJson(illust)
        block(context, illust.id, json, EntityType.ILLUST, RecordType.BLOCK_ILLUST)
    }

    fun blockNovel(context: Context, novel: Novel) {
        val json = Shaft.sGson.toJson(novel)
        block(context, novel.id, json, EntityType.NOVEL, RecordType.BLOCK_NOVEL)
    }

    fun blockUser(context: Context, user: User) {
        val json = Shaft.sGson.toJson(user)
        block(context, user.id, json, EntityType.USER, RecordType.BLOCK_USER)
    }

    // 调用删除方法
    fun unblockIllust(context: Context, illust: Illust) {
        scope.launch {
            deleteEntity(context, RecordType.BLOCK_ILLUST, illust.id)
        }
    }

    fun unblockNovel(context: Context, novel: Novel) {
        scope.launch {
            deleteEntity(context, RecordType.BLOCK_NOVEL, novel.id)
        }
    }

    fun unblockUser(context: Context, user: User) {
        scope.launch {
            deleteEntity(context, RecordType.BLOCK_USER, user.id)
        }
    }

    fun isWorkBlocked(illustId: Long): Boolean {
        return _blockingIllustIds.get().contains(illustId)
    }

    // ---- 稍后再看 ----

    private fun saveWatchLater(context: Context, row: GeneralEntity, fetchedAt: Long = 0): Boolean {
        val repository = watchLater?.get() ?: return insertEntity(context, row)
        repository.save(row, fetchedAt)
        cacheFor(row.recordType)?.addId(row.id)
        return true
    }

    private fun removeWatchLater(context: Context, recordType: Int, id: Long): Boolean {
        val repository = watchLater?.get() ?: return deleteEntity(context, recordType, id)
        repository.remove(recordType, id)
        cacheFor(recordType)?.removeId(id)
        return true
    }

    private fun clearWatchLater(context: Context, recordType: Int) {
        val repository = watchLater?.get()
        if (repository != null) {
            repository.clear(recordType)
        } else {
            AppDatabase.getAppDatabase(context).generalDao().deleteAllByRecordType(recordType)
        }
        cacheFor(recordType)?.set(emptySet())
    }

    fun addToWatchLater(context: Context, illust: Illust) {
        val json = Shaft.sGson.toJson(illust)
        scope.launch {
            if (saveWatchLater(
                    context,
                    GeneralEntity(illust.id, json, EntityType.ILLUST, RecordType.WATCH_LATER),
                    illust.metadataFetchedAt
                )
            ) {
                notifyWatchLaterChanged(EntityType.ILLUST)
                ceui.pixiv.sync.notifyCloudSyncChanged(context, ceui.pixiv.sync.SyncCollections.WATCH_LATER)
            }
        }
    }

    fun addNovelToWatchLater(context: Context, novel: Novel) {
        val json = Shaft.sGson.toJson(novel)
        scope.launch {
            if (saveWatchLater(context, GeneralEntity(novel.id, json, EntityType.NOVEL, RecordType.WATCH_LATER_NOVEL))) {
                notifyWatchLaterChanged(EntityType.NOVEL)
                ceui.pixiv.sync.notifyCloudSyncChanged(context, ceui.pixiv.sync.SyncCollections.WATCH_LATER)
            }
        }
    }

    fun removeFromWatchLater(context: Context, illustId: Long) {
        scope.launch {
            if (removeWatchLater(context, RecordType.WATCH_LATER, illustId)) {
                notifyWatchLaterChanged(EntityType.ILLUST)
                ceui.pixiv.sync.notifyCloudSyncChanged(context, ceui.pixiv.sync.SyncCollections.WATCH_LATER)
            }
        }
    }

    fun removeNovelFromWatchLater(context: Context, novelId: Long) {
        scope.launch {
            if (removeWatchLater(context, RecordType.WATCH_LATER_NOVEL, novelId)) {
                notifyWatchLaterChanged(EntityType.NOVEL)
                ceui.pixiv.sync.notifyCloudSyncChanged(context, ceui.pixiv.sync.SyncCollections.WATCH_LATER)
            }
        }
    }

    fun clearIllustWatchLater(context: Context) {
        scope.launch {
            clearWatchLater(context, RecordType.WATCH_LATER)
            notifyWatchLaterChanged(EntityType.ILLUST)
            ceui.pixiv.sync.notifyCloudSyncChanged(context, ceui.pixiv.sync.SyncCollections.WATCH_LATER)
        }
    }

    fun clearNovelWatchLater(context: Context) {
        scope.launch {
            clearWatchLater(context, RecordType.WATCH_LATER_NOVEL)
            notifyWatchLaterChanged(EntityType.NOVEL)
            ceui.pixiv.sync.notifyCloudSyncChanged(context, ceui.pixiv.sync.SyncCollections.WATCH_LATER)
        }
    }

    // 插画与小说各查各的集合：两条 id 序列会撞号，取并集会把「隔壁那个同号作品已加入」
    // 误报成本作品已加入，再点一下就把隔壁那条删了。
    fun isInWatchLater(illustId: Long): Boolean {
        return _watchLaterIllustIds.get().contains(illustId)
    }

    fun isNovelInWatchLater(novelId: Long): Boolean {
        return _watchLaterNovelIds.get().contains(novelId)
    }

    // ---- 置顶作者 ----

    /**
     * 置顶一个作者。存全量 User JSON —— 搜索首页那排要画头像和昵称，只存 uid 的话每次进
     * 搜索页都得为每个置顶作者发一次 detail 请求，离线时还什么都画不出来。
     * 昵称/头像会过期，但点进去就是作者主页，那里拿的是新鲜数据；这份快照只用于那一排格子。
     */
    fun pinUser(context: Context, user: User) {
        val json = Shaft.sGson.toJson(user)
        scope.launch {
            if (insertEntity(context, GeneralEntity(user.id, json, EntityType.USER, RecordType.PINNED_USER))) {
                ceui.pixiv.sync.notifyCloudSyncChanged(context, ceui.pixiv.sync.SyncCollections.PINNED)
            }
        }
    }

    fun unpinUser(context: Context, userId: Long) {
        scope.launch {
            if (deleteEntity(context, RecordType.PINNED_USER, userId)) {
                ceui.pixiv.sync.notifyCloudSyncChanged(context, ceui.pixiv.sync.SyncCollections.PINNED)
            }
        }
    }

    fun isUserPinned(userId: Long): Boolean {
        return _pinnedUserIds.get().contains(userId)
    }

    /**
     * 取消置顶并**等落库完成**。列表页删完要立刻重查 DB，用上面那个 fire-and-forget 的
     * [unpinUser] 会和重查赛跑、刷出还没删掉的旧行。菜单那种「点完就走」的调用点仍用 [unpinUser]。
     * 同样切到 [serialDispatcher]，与 fire-and-forget 的 [pinUser] / [unpinUser] 严格保序。
     */
    suspend fun deletePinnedUser(context: Context, userId: Long) {
        deletePinnedUserInternal(context, userId)
    }

    private suspend fun deletePinnedUserInternal(context: Context, userId: Long): Boolean =
        withContext(serialDispatcher) {
            val deleted = deleteEntity(context, RecordType.PINNED_USER, userId)
            if (deleted) {
                ceui.pixiv.sync.notifyCloudSyncChanged(context, ceui.pixiv.sync.SyncCollections.PINNED)
            }
            deleted
        }

    /**
     * 供 legacy Java 页面使用：与 [deletePinnedUser] 同一条落库队列，仅在删除成功后回主线程回调 [onDone]，
     * 让调用方在 DB 已删干净后再摘条/重载，不再和后台写入赛跑，也不在失败时误报成功。
     */
    fun deletePinnedUserAsync(context: Context, userId: Long, onDone: Runnable) {
        JavaAsync.appScope.launch {
            val deleted = try {
                deletePinnedUserInternal(context.applicationContext ?: context, userId)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                Timber.w(e, "deletePinnedUserAsync failed")
                false
            }
            if (deleted) {
                onDone.run()
            }
        }
    }

    /** 清空置顶作者，同样等落库完成（理由见 [deletePinnedUser]）。 */
    suspend fun clearPinnedUsers(context: Context) {
        withContext(serialDispatcher) {
            try {
                AppDatabase.getAppDatabase(context).generalDao()
                    .deleteAllByRecordType(RecordType.PINNED_USER)
                _pinnedUserIds.set(emptySet())
                ceui.pixiv.sync.notifyCloudSyncChanged(context, ceui.pixiv.sync.SyncCollections.PINNED)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                Timber.e(ex, "Error clearing pinned users")
            }
        }
    }

    /**
     * 备份还原直接往 general_table 灌了 PINNED_USER 行，内存集合必须整份重读 ——
     * 否则作者主页「更多」菜单按旧集合摆「置顶 / 取消置顶」，与列表页对不上。
     */
    fun refreshPinnedUsers(context: Context) {
        scope.launch {
            val ids = AppDatabase.getAppDatabase(context).generalDao()
                .getAllIdsByRecordType(RecordType.PINNED_USER)
            _pinnedUserIds.set(ids.toImmutableSnapshot())
        }
    }

    /** 跨端云同步回写稍后再看后重刷内存集合，保证长按菜单与卡片态实时一致。 */
    fun refreshWatchLater(context: Context) {
        scope.launch {
            val dao = AppDatabase.getAppDatabase(context).generalDao()
            _watchLaterIllustIds.set(dao.getAllIdsByRecordType(RecordType.WATCH_LATER).toImmutableSnapshot())
            _watchLaterNovelIds.set(dao.getAllIdsByRecordType(RecordType.WATCH_LATER_NOVEL).toImmutableSnapshot())
        }
    }

    /**
     * 稍后再看列表变更后经 `:communication` 发布事件，对应 tab 收到后在主线程重新拉 DB。
     * [ceui.pixiv.communication.EventPublisher.tryPublish] 线程安全，IO 线程调用无阻塞。
     *
     * 带上 `entityType`：插画 tab 和小说 tab 同时活着，收方按类型早退，避免跨 tab 整表重读。
     */
    private fun notifyWatchLaterChanged(entityType: Int) {
        context.appEventBusOrNull()?.publishWatchLaterChanged(entityType)
    }

    @VisibleForTesting
    internal suspend fun awaitIdle() {
        withContext(serialDispatcher) { }
    }

    @VisibleForTesting
    internal fun closeForTest() {
        scope.cancel()
    }

    private companion object {
        val defaultExceptionHandler = CoroutineExceptionHandler { _, throwable ->
            Timber.e(throwable, "EntityWrapper background operation failed")
        }

        fun Collection<Long>.toImmutableSnapshot(): Set<Long> =
            if (isEmpty()) emptySet() else HashSet(this)

        fun AtomicReference<Set<Long>>.addId(id: Long) {
            while (true) {
                val current = get()
                if (id in current) return
                val next = HashSet<Long>(current.size + 1).apply {
                    addAll(current)
                    add(id)
                }
                if (compareAndSet(current, next)) return
            }
        }

        fun AtomicReference<Set<Long>>.removeId(id: Long) {
            while (true) {
                val current = get()
                if (id !in current) return
                val next = if (current.size == 1) {
                    emptySet()
                } else {
                    HashSet<Long>(current.size - 1).apply {
                        addAll(current)
                        remove(id)
                    }
                }
                if (compareAndSet(current, next)) return
            }
        }
    }
}
