package ceui.pixiv.cache

import android.os.Looper
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import ceui.lisa.models.ModelObject
import ceui.lisa.models.ObjectSpec
import ceui.loxia.Novel
import ceui.loxia.User
import ceui.pixiv.actions.FollowVisibility
import ceui.pixiv.api.model.Article
import ceui.pixiv.api.model.Illust
import ceui.pixiv.api.model.UserPreview
import ceui.pixiv.api.model.UserResponse
import ceui.pixiv.plaza.PlazaPostCacheEntry
import ceui.pixiv.utils.withCachedRestrictedCaption
import com.google.gson.Gson
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import timber.log.Timber
import java.io.Serializable
import kotlin.reflect.KClass


data class ObjectKey(
    val id: Long,
    val type: Int
) : Serializable

/**
 * 单个画师的统一关注态快照（单一真源 = [ObjectPool] 的 `User.is_followed` + [FollowVisibility] 的私密标记）。
 */
data class UserFollowState(
    val isFollowed: Boolean?,
    val isPrivate: Boolean,
)

/**
 * 进程级的「同一实体只有一份可观察状态」池：列表页 / 详情页 / 收藏动作对同一 Illust、User、
 * Novel 的更新都汇到同一个 [MutableStateFlow]，谁订阅谁就看到最新值。这是它必须是进程级的
 * 理由——它的价值就在于跨页面共享。
 *
 * ## 响应式原语（StateFlow 为主，LiveData 仅作老页懒桥接）
 *
 * - 池内主存储是每个 key 一份 [MutableStateFlow]：任意线程写入都线程安全且立即可见；
 *   新代码通过 [observe] / [observeIllust] / [observeUser] / [observeNovel] / [observeFollowState]
 *   及 [current] 消费，不触碰、不分配 `LiveData`。
 * - 老页面调用 [get] / [getIllust] / [getNovel] 时，才为该条目懒挂一份同步镜像的 [MutableLiveData]
 *   作为兼容桥接（无观察者时 `LiveData.value` 依然立即可读，与历史行为完全一致）。
 *
 * ## 有界 + LRU
 *
 * 池按访问序 LRU，上限 [MAX_ENTRIES]。淘汰只是把 `key → PoolEntry` 这条映射从池里移除，
 * 不会碰已交付出去的 `StateFlow` / `LiveData`；**仍有任意活跃 Flow 订阅者或 LiveData 观察者的条目
 * 不会被淘汰**（见 [trimLocked]），被踢的只有已经没人看的。
 */
object ObjectPool {

    const val TAG = "updateObjectPool"

    /** 见类注释「有界 + LRU」。 */
    private const val MAX_ENTRIES = 2048

    private val lock = Any()

    /**
     * 单个条目的权威状态容器：[stateFlow] 是唯一真源；[bridgeLiveData] 仅在旧代码调用
     * [getFromMap] 时按需创建，并与 [stateFlow] 保持同步。
     */
    private class PoolEntry(initial: Any? = null) {
        val stateFlow: MutableStateFlow<Any?> = MutableStateFlow(initial)

        @Volatile
        var bridgeLiveData: MutableLiveData<Any>? = null

        /**
         * 仅用于 `ObjectSpec.KUser` 条目的权威关注态流（按需懒建，其它类型不分配）：
         * 池中已有真实 [User] 时与 `User.is_followed` 同步；池中尚无 [User] 时单独承载
         * `followUser`/`unFollowUser` 的关注态，避免伪造空壳 [User] 污染下游。
         */
        @Volatile
        var followStateFlow: MutableStateFlow<Boolean?>? = null

        fun getOrCreateLiveData(): MutableLiveData<Any> = synchronized(this) {
            bridgeLiveData?.let { return it }
            val current = stateFlow.value
            val created = if (current != null) MutableLiveData(current) else MutableLiveData()
            bridgeLiveData = created
            created
        }

        fun getOrCreateFollowStateFlow(): MutableStateFlow<Boolean?> = synchronized(this) {
            getOrCreateFollowStateFlowLocked()
        }

        private fun getOrCreateFollowStateFlowLocked(): MutableStateFlow<Boolean?> {
            followStateFlow?.let { return it }
            val created = MutableStateFlow((stateFlow.value as? User)?.is_followed)
            followStateFlow = created
            return created
        }

        fun publish(value: Any, isMain: Boolean) {
            update(isMain) { value }
        }

        fun <T : Any> update(isMain: Boolean, transform: (Any?) -> T?): T? {
            val value: T
            val live = synchronized(this) {
                value = transform(stateFlow.value) ?: return null
                stateFlow.value = value
                if (value is User) {
                    followStateFlow?.value = value.is_followed
                }
                bridgeLiveData
            }
            if (live != null) {
                dispatchValue(live, value, isMain)
            }
            return value
        }

        fun setFollowed(followed: Boolean, isMain: Boolean) {
            var updatedUser: User? = null
            val live = synchronized(this) {
                val current = stateFlow.value as? User
                if (current != null) {
                    val next = current.copy(is_followed = followed)
                    updatedUser = next
                    stateFlow.value = next
                    followStateFlow?.value = followed
                    bridgeLiveData
                } else {
                    getOrCreateFollowStateFlowLocked().value = followed
                    null
                }
            }
            val user = updatedUser
            if (live != null && user != null) {
                dispatchValue(live, user, isMain)
            }
        }

        fun clearFollowState() {
            synchronized(this) {
                followStateFlow?.value = null
            }
        }

        fun currentFollowed(): Boolean? =
            (stateFlow.value as? User)?.is_followed ?: followStateFlow?.value

        fun hasActiveObservers(): Boolean =
            stateFlow.subscriptionCount.value > 0 ||
                (bridgeLiveData?.hasObservers() == true) ||
                ((followStateFlow?.subscriptionCount?.value ?: 0) > 0)
    }

    /** 访问序 LinkedHashMap 实现 LRU；只在 [lock] 内碰。淘汰见 [trimLocked]。 */
    private val store: LinkedHashMap<ObjectKey, PoolEntry> =
        LinkedHashMap(MAX_ENTRIES, 0.75f, true)

    /**
     * 超限时从最旧的一端起淘汰，但**跳过仍有观察者（StateFlow 订阅者或 LiveData 观察者）的条目**。
     * 必须在 [lock] 内调用。
     */
    private fun trimLocked() {
        if (store.size <= MAX_ENTRIES) return
        val it = store.entries.iterator()
        while (store.size > MAX_ENTRIES && it.hasNext()) {
            val entry = it.next()
            if (entry.value.hasActiveObservers()) continue
            it.remove()
            // 条目走了，「detail 确认过」的标记也没有存在意义（下次 update 会重新置）。
            fullVersionKeys.remove(entry.key)
            untrustedViewerKeys.remove(entry.key)
        }
    }

    /** 当前池内条目数，只供日志 / 调试。 */
    val size: Int
        get() = synchronized(lock) { store.size }

    /** Main thread: safety changes invalidate every retained plaza view, including offscreen details. */
    fun invalidatePlaza(viewerUid: Long, revision: Long) {
        val entries = synchronized(lock) {
            store.values.mapNotNull { poolEntry ->
                (poolEntry.stateFlow.value as? PlazaPostCacheEntry)
                    ?.takeIf { it.viewerUid == viewerUid }
                    ?.let { poolEntry to it }
            }
        }
        val isMain = isMainThread()
        entries.forEach { (poolEntry, entry) ->
            poolEntry.publish(
                PlazaPostCacheEntry(entry.id, viewerUid, null, System.currentTimeMillis(), revision),
                isMain,
            )
        }
    }

    /**
     * 账号切换 / 退出登录时清理上一账号的 viewer 视角态（收藏 / 关注），
     * 避免账号 A 的红心与关注态跨账号泄露到账号 B。
     */
    fun resetViewerStateOnAccountSwitch() {
        val updates = ArrayList<Pair<PoolEntry, Any>>()
        val followResets = ArrayList<PoolEntry>()
        synchronized(lock) {
            store.forEach { (key, entry) ->
                when (val value = entry.stateFlow.value) {
                    is Illust -> {
                        untrustedViewerKeys.add(key)
                        val sanitized = value.withoutViewerState()
                        if (sanitized != value) updates.add(entry to sanitized)
                    }

                    is User -> {
                        untrustedViewerKeys.add(key)
                        val sanitized = value.withoutViewerState()
                        if (sanitized != value) {
                            updates.add(entry to sanitized)
                        } else if (entry.followStateFlow?.value != null) {
                            followResets.add(entry)
                        }
                    }

                    is Novel -> {
                        untrustedViewerKeys.add(key)
                        if (value.is_bookmarked != null) {
                            updates.add(entry to value.copy(is_bookmarked = null))
                        }
                    }

                    null -> {
                        if (key.type == ObjectSpec.KUser && entry.followStateFlow?.value != null) {
                            untrustedViewerKeys.add(key)
                            followResets.add(entry)
                        }
                    }
                }
            }
        }
        val isMain = isMainThread()
        updates.forEach { (entry, sanitized) -> entry.publish(sanitized, isMain) }
        followResets.forEach { it.clearFollowState() }
    }

    fun putUserPreview(preview: UserPreview) {
        preview.user?.let { user ->
            update(user)
        }

        preview.illusts?.forEach { illust ->
            update(illust)
        }
    }

    fun updateIllust(illust: Illust) {
        update(illust)
        illust.user?.let { user ->
            update(user)
        }
    }

    /**
     * 作品列表批量合池。
     *
     * 内部自动处理：
     *  - 批次内作者去重（同画师多张作品只合入一次 User 条目，避免同画师连发作品时反复 merge 与打池）；
     *  - 统一调用 [updateObjects] 走单次加锁事务。
     */
    @JvmOverloads
    fun updateIllusts(illusts: Collection<Illust>, isTrusted: Boolean = false) {
        if (illusts.isEmpty()) return
        if (illusts.size == 1) {
            val single = illusts.first()
            if (isTrusted) updateIllustTrusted(single) else updateIllust(single)
            return
        }
        val items = ArrayList<ModelObject>(illusts.size * 2)
        val seenAuthors = HashSet<Long>()
        for (illust in illusts) {
            items.add(illust)
            val user = illust.user
            if (user != null && user.id > 0L && seenAuthors.add(user.id)) {
                items.add(user)
            }
        }
        updateObjects(items, isFullVersion = false, isTrusted = isTrusted)
    }

    /**
     * 官方作品列表批量合池，并将作品与作者条目的 viewer 态重置为可信。
     */
    fun updateIllustsTrusted(illusts: Collection<Illust>) {
        updateIllusts(illusts, isTrusted = true)
    }

    // ── 主响应式 API（StateFlow / Flow） ───────────────────────────────────────

    inline fun <reified ObjectT : ModelObject> observe(id: Long): StateFlow<ObjectT?> =
        observeFromMap(ObjectT::class, id)

    fun <ObjectT : ModelObject> observeFromMap(objClass: KClass<ObjectT>, id: Long): StateFlow<ObjectT?> {
        val key = ObjectKey(id, findObjectSpec(objClass))
        @Suppress("UNCHECKED_CAST")
        return synchronized(lock) {
            store.getOrPut(key) { PoolEntry() }.also { trimLocked() }.stateFlow
        } as StateFlow<ObjectT?>
    }

    fun observeIllust(illustId: Long): StateFlow<Illust?> = observe(illustId)

    fun observeNovel(novelId: Long): StateFlow<Novel?> = observe(novelId)

    fun observeUser(userId: Long): StateFlow<User?> = observe(userId)

    private fun observeUserFollowed(userId: Long): StateFlow<Boolean?> {
        val key = ObjectKey(userId, ObjectSpec.KUser)
        val entry = synchronized(lock) {
            store.getOrPut(key) { PoolEntry() }.also { trimLocked() }
        }
        return entry.getOrCreateFollowStateFlow()
    }

    /** 统一观察单个画师的「是否关注 + 是否悄悄关注」，合并 [ObjectPool] 与 [FollowVisibility] 两条通道。 */
    fun observeFollowState(userId: Long): Flow<UserFollowState> =
        combine(
            observeUserFollowed(userId),
            FollowVisibility.observeIsPrivate(userId),
        ) { followed, isPrivate ->
            UserFollowState(
                isFollowed = followed,
                isPrivate = followed == true && isPrivate,
            )
        }.distinctUntilChanged()

    /**
     * 同步读取画师当前关注态（优先读池中 [User]，池中无实体时回退到 [followUser]/[unFollowUser]
     * 写入的权威关注态；不新建空条目、不分配 LiveData）。
     */
    fun currentUserFollowed(userId: Long): Boolean? {
        if (userId <= 0L) return null
        val key = ObjectKey(userId, ObjectSpec.KUser)
        return synchronized(lock) { store[key] }?.currentFollowed()
    }

    /** 同步读取当前池中快照（不新建空条目、不分配 LiveData）。 */
    inline fun <reified ObjectT : ModelObject> current(id: Long): ObjectT? =
        currentFromMap(ObjectT::class, id)

    fun <ObjectT : ModelObject> currentFromMap(objClass: KClass<ObjectT>, id: Long): ObjectT? {
        val key = ObjectKey(id, findObjectSpec(objClass))
        @Suppress("UNCHECKED_CAST")
        return synchronized(lock) { store[key]?.stateFlow?.value } as? ObjectT
    }

    // ── 老页兼容 API（按需懒建 LiveData 桥接） ──────────────────────────────────

    /**
     * @param illustId The id of specified illustration
     * @return LiveData bridge backed by [observeIllust]
     */
    fun getIllust(illustId: Long): LiveData<Illust> {
        return get(illustId)
    }

    fun getNovel(novelId: Long): LiveData<Novel> {
        return get(novelId)
    }

    fun updateUser(user: User) {
        update(user)
    }

    fun followUser(userId: Long) = setUserFollowed(userId, followed = true)

    fun unFollowUser(userId: Long) = setUserFollowed(userId, followed = false)

    private fun setUserFollowed(userId: Long, followed: Boolean) {
        if (userId <= 0L) return
        // 用户自己的关注动作（服务端确认 / 乐观 + 回滚）本身就是权威值；
        // 池中已有真实 User 时原子更新其 is_followed；若尚无 User（如作品独立入池或被 LRU 淘汰），
        // 只写独立 followStateFlow 驱动观察者与同步读取，绝不伪造空壳 User 污染下游调用方。
        val key = ObjectKey(userId, ObjectSpec.KUser)
        val entry = synchronized(lock) {
            untrustedViewerKeys.remove(key)
            store.getOrPut(key) { PoolEntry() }.also { trimLocked() }
        }
        entry.setFollowed(followed, isMainThread())
    }

    /**
     * @param id The id of the object
     * @return LiveData compatibility bridge backed by the internal [StateFlow]
     */
    inline fun <reified ObjectT : ModelObject> get(id: Long): LiveData<ObjectT> {
        return getFromMap(ObjectT::class, id)
    }

    /**
     * @param objClass The data source
     * @param id The id of the object
     * @return LiveData compatibility bridge backed by the internal [StateFlow]
     */
    fun <ObjectT : ModelObject> getFromMap(objClass: KClass<ObjectT>, id: Long): LiveData<ObjectT> {
        val key = ObjectKey(id, findObjectSpec(objClass))
        @Suppress("UNCHECKED_CAST")
        return synchronized(lock) {
            store.getOrPut(key) { PoolEntry() }.also { trimLocked() }.getOrCreateLiveData()
        } as LiveData<ObjectT>
    }

    inline fun <reified ObjectT : ModelObject> update(
        obj: ObjectT,
        isFullVersion: Boolean = false
    ) {
        return updateObjectPool(obj, isFullVersion)
    }

    /** 更新对象池（内部 StateFlow 任意线程安全；若挂了兼容 LiveData 桥则自动区分主/后台线程分发）。 */
    fun <ObjectT : ModelObject> updateObjectPool(obj: ObjectT, isFullVersion: Boolean) {
        updateObjectPool(obj, isFullVersion, merge = null)
    }

    internal fun updateIllustDetail(illust: Illust): Illust =
        updateObjectPool(illust, isFullVersion = true) { current ->
            illust.withCachedRestrictedCaption(current as? Illust)
        } as Illust

    /** 只改已有作品的简介字段，保留最新作品和 viewer 态的可信度。 */
    internal fun completeWebCaption(illustId: Long, caption: String): Illust? {
        val entry = synchronized(lock) { store[ObjectKey(illustId, ObjectSpec.Illust)] } ?: return null
        return entry.update(isMainThread()) { value ->
            val current = value as? Illust ?: return@update null
            if (!current.caption.isNullOrEmpty()) return@update null
            current.copy(caption = caption.takeIf(String::isNotEmpty) ?: current.caption, isWebCaptionEmpty = caption.isEmpty())
        } ?: entry.stateFlow.value as? Illust
    }

    /** 只回写已有插画的评论开关（来自 /v3/illust/comments），保留其余字段与 viewer 态。 */
    internal fun updateIllustCommentAccessControl(illustId: Long, commentAccessControl: Int) {
        val entry = synchronized(lock) { store[ObjectKey(illustId, ObjectSpec.Illust)] } ?: return
        entry.update(isMainThread()) { value ->
            val current = value as? Illust ?: return@update null
            if (current.comment_access_control == commentAccessControl) return@update null
            current.copy(comment_access_control = commentAccessControl)
        }
    }

    /** 只回写已有小说的评论开关（来自 /v3/novel/comments），保留其余字段与 viewer 态。 */
    internal fun updateNovelCommentAccessControl(novelId: Long, commentAccessControl: Int) {
        val entry = synchronized(lock) { store[ObjectKey(novelId, ObjectSpec.KNovel)] } ?: return
        entry.update(isMainThread()) { value ->
            val current = value as? Novel ?: return@update null
            if (current.comment_access_control == commentAccessControl) return@update null
            current.copy(comment_access_control = commentAccessControl)
        }
    }

    private fun <ObjectT : ModelObject> updateObjectPool(
        obj: ObjectT,
        isFullVersion: Boolean,
        merge: ((Any?) -> ObjectT)?,
    ): Any {
        val key = ObjectKey(obj.objectUniqueId, obj.objectType)
        val storedEntry: PoolEntry
        val created: Boolean
        synchronized(lock) {
            if (isFullVersion) {
                fullVersionKeys.add(key)
                // detail 整体覆盖 = 当前用户视角的权威值，之前的不可信标记到此为止。
                untrustedViewerKeys.remove(key)
            }
            val existing = store[key]
            created = existing == null
            storedEntry = existing ?: PoolEntry(obj).also { store[key] = it; trimLocked() }
        }
        // 单条目内完成读改写，避免并发的列表、详情或 Web 简介写入覆盖彼此的字段。
        val value = if (created) {
            obj
        } else {
            checkNotNull(
                storedEntry.update(isMainThread()) { lastValue ->
                    mergeIntoPoolEntry(storedEntry, lastValue, obj, isFullVersion, merge)
                }
            )
        }
        Timber.tag(TAG).d("对象池大小：%d", size)
        return value
    }

    /**
     * 判断当前调用线程是否为主线程。
     * 在无 Looper 的纯单元测试环境下回退为 true，保证 InstantTaskExecutorRule 直接同步分发。
     */
    private fun isMainThread(): Boolean {
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull() ?: return true
        return Looper.myLooper() == mainLooper
    }

    /**
     * 分发兼容 LiveData 值：主线程优先使用同步 setValue，后台线程直接走异步 postValue，
     * 避免后台线程触发 IllegalStateException 产生高频异常调用栈开销。
     */
    private fun dispatchValue(storedObject: MutableLiveData<Any>, value: Any, isMain: Boolean) {
        if (isMain) {
            try {
                storedObject.value = value
            } catch (_: Exception) {
                storedObject.postValue(value)
            }
        } else {
            storedObject.postValue(value)
        }
    }

    /**
     * 批量合池通用事务接口。
     *
     * 一次性加锁：
     *  - 计算并写入新对象的 [PoolEntry]（只建 StateFlow，不分配 LiveData）；
     *  - 收集已存在条目的引用（更新与 merge 留到锁外做，避免回调持锁）；
     *  - 若 isTrusted / isFullVersion 为真，同步维护权威/可信度标记；
     *  - 整个批次只在最后调用一次 [trimLocked]；
     *  - 统一打印单条聚合日志，避免整页列表打池时产生几十条高频 Logcat。
     */
    @JvmOverloads
    fun updateObjects(
        objects: Collection<ModelObject>,
        isFullVersion: Boolean = false,
        isTrusted: Boolean = false
    ) {
        if (objects.isEmpty()) return
        if (objects.size == 1) {
            val single = objects.first()
            updateObjectPool(single, isFullVersion = isFullVersion)
            if (isTrusted) {
                markViewerStateTrusted(single.objectUniqueId, single.objectType)
            }
            return
        }
        val toUpdateOutsideLock = ArrayList<Pair<PoolEntry, ModelObject>>()
        synchronized(lock) {
            for (obj in objects) {
                val key = ObjectKey(obj.objectUniqueId, obj.objectType)
                if (isFullVersion) {
                    fullVersionKeys.add(key)
                    untrustedViewerKeys.remove(key)
                } else if (isTrusted) {
                    untrustedViewerKeys.remove(key)
                }
                val existing = store[key]
                if (existing == null) {
                    store[key] = PoolEntry(obj)
                } else {
                    toUpdateOutsideLock.add(existing to obj)
                }
            }
            trimLocked()
        }
        val isMain = isMainThread()
        for ((storedEntry, obj) in toUpdateOutsideLock) {
            storedEntry.update(isMain) { lastValue ->
                mergeIntoPoolEntry(storedEntry, lastValue, obj, isFullVersion)
            }
        }
        Timber.tag(TAG).d(
            "批量事务合池完成：合入 %d 个条目，当前对象池大小：%d",
            objects.size,
            size
        )
    }

    private fun <ObjectT : ModelObject> mergeIntoPoolEntry(
        entry: PoolEntry,
        lastValue: Any?,
        obj: ObjectT,
        isFullVersion: Boolean,
        merge: ((Any?) -> ObjectT)? = null,
    ): Any = when {
        merge != null -> merge(lastValue)
        isFullVersion || lastValue === obj -> obj
        lastValue == null -> {
            val pendingFollow = entry.followStateFlow?.value
            if (obj is User && obj.is_followed == null && pendingFollow != null) {
                obj.copy(is_followed = pendingFollow)
            } else {
                obj
            }
        }
        else -> mergeKeepingExisting(obj.javaClass, lastValue, obj)
    }

    /**
     * 收到过 isFullVersion=true(detail 接口整体覆盖)更新的 key。详情页用它区分
     * 「列表接口不定期掐掉的空 caption」和「detail 确认过的真无简介」:前者要回源补拉,
     * 后者不该反复白拉(#960,见 [hasTrustedCaption])。进程内存活即可,
     * 重启后代价不过是每个空简介作品多拉一次 detail。随条目一起 LRU 淘汰;只在 [lock] 内碰。
     */
    private val fullVersionKeys = mutableSetOf<ObjectKey>()

    /** 见下方「viewer 态可信度」。与 [fullVersionKeys] 同生命周期：随条目一起 LRU 淘汰。只在 [lock] 内碰。 */
    private val untrustedViewerKeys = mutableSetOf<ObjectKey>()

    fun hasFullIllustVersion(illustId: Long): Boolean {
        return synchronized(lock) { ObjectKey(illustId, ObjectSpec.Illust) in fullVersionKeys }
    }

    // ── viewer 态可信度 ────────────────────────────────────────────────────────
    //
    // 池里的 `is_bookmarked` / `user.is_followed` 只有在**当前用户视角**下才成立：官方列表接口、
    // detail 接口、用户自己的收藏 / 关注动作产出的值才算数；自建源（shaft-api-v2）上报快照、
    // 借号搜索、浏览历史快照里的是上报者 / 借来账号的状态。
    //
    // 脏值一旦进池就**不会自愈**：详情页用 isFullDetail() 短路回源（图片字段齐全就一次 detail
    // 都不发），所以进程内没有任何机会把它改回来，只能重启。因此：
    //  - 写侧：这类来源进池前一律清成「未知」（null，不是 false）并打上不可信标记；
    //  - 读侧：标记不可信的条目，收藏 / 关注态改由本地镜像「只升不降」地补（见
    //    [ceui.pixiv.db.mirror.BookmarkMirrorService.bookmarkedAmong]）。
    //
    // 标记随条目一起 LRU 淘汰；detail 整体覆盖（isFullVersion）与用户自己的收藏 / 关注动作
    // 都会把它清掉 —— 那两种写入本身就是权威的。

    /** 这条池条目的 viewer 态不是当前用户的视角，读之前必须先问镜像。 */
    fun markViewerStateUntrusted(id: Long, type: Int) {
        synchronized(lock) { untrustedViewerKeys.add(ObjectKey(id, type)) }
    }

    /** 这条池条目的 viewer 态已被权威来源确认（detail 覆盖 / 用户自己的动作）。 */
    fun markViewerStateTrusted(id: Long, type: Int) {
        synchronized(lock) { untrustedViewerKeys.remove(ObjectKey(id, type)) }
    }

    fun isViewerStateTrusted(id: Long, type: Int): Boolean {
        return synchronized(lock) { ObjectKey(id, type) !in untrustedViewerKeys }
    }

    fun isIllustViewerStateTrusted(illustId: Long): Boolean =
        isViewerStateTrusted(illustId, ObjectSpec.Illust)

    /**
     * 把一条**来源不可信**的作品放进池：收藏 / 关注态清成 null（未知）并打标记。
     *
     * 作者条目只在池里还没有它的时候才打标记 —— 已有的那条可能是画师主页 / detail 写进来的
     * 权威值，不能因为一张榜单卡经过就被降级。
     */
    fun seedUntrusted(illust: Illust) {
        val sanitized = illust.withoutViewerState()
        val authorId = sanitized.user?.id ?: 0L
        val authorAbsent =
            authorId > 0L && current<User>(authorId) == null && currentUserFollowed(authorId) == null
        markViewerStateUntrusted(sanitized.id, ObjectSpec.Illust)
        updateIllust(sanitized)
        if (authorAbsent) {
            markViewerStateUntrusted(authorId, ObjectSpec.KUser)
        }
    }

    /**
     * 官方列表页合池：写入后把 viewer 态重新标成可信。
     */
    fun updateIllustTrusted(illust: Illust) {
        updateIllust(illust)
        markViewerStateTrusted(illust.id, ObjectSpec.Illust)
        // 作者条目跟着一起写了，同理：别让 seedUntrusted 早先留下的标记把这份关注态再交给镜像降级。
        illust.user?.id?.takeIf { it > 0L }?.let { markViewerStateTrusted(it, ObjectSpec.KUser) }
    }

    /**
     * 用镜像结论覆盖池里这条作品的 viewer 态，**绕过 [mergeKeepingExisting]**。
     */
    fun applyMirroredViewerState(illustId: Long, bookmarked: Boolean?, followed: Boolean?) {
        val illustEntry =
            synchronized(lock) { store[ObjectKey(illustId, ObjectSpec.Illust)] } ?: return
        val current = illustEntry.stateFlow.value as? Illust ?: return
        val author = current.user
        val isMain = isMainThread()
        val nextIllust = current.copy(
            is_bookmarked = bookmarked,
            user = author?.copy(is_followed = followed),
        )
        if (nextIllust != current) {
            illustEntry.publish(nextIllust, isMain)
        }
        if (author == null) return
        val userEntry =
            synchronized(lock) { store[ObjectKey(author.id, ObjectSpec.KUser)] } ?: return
        val currentUser = userEntry.stateFlow.value as? User ?: return
        if (currentUser.is_followed == followed) return
        userEntry.publish(currentUser.copy(is_followed = followed), isMain)
    }

    private val gson: Gson = Gson()

    /**
     * 列表接口返回的是「精简版」对象，往往缺少 detail 接口才有的字段（典型：caption）。
     * 池里已存在更完整的旧值时，新值只用来「补充」自己实际带值的字段，绝不让空/缺失的字段
     * 覆盖旧值的非空字段。这样后到的精简列表更新（如作者其他作品、用户作品列表）不会把
     * 已经展示出来的简介等抹掉。isFullVersion=true 的 detail 更新仍走整体覆盖。
     */
    private fun <T : Any> mergeKeepingExisting(clazz: Class<T>, old: Any, fresh: T): Any =
        try {
            val oldJson = gson.toJsonTree(old).asJsonObject
            val freshJson = gson.toJsonTree(fresh).asJsonObject
            for ((key, oldValue) in oldJson.entrySet()) {
                if (oldValue == null || oldValue.isJsonNull) continue
                val freshValue = freshJson.get(key)
                val freshIsBlank = freshValue == null || freshValue.isJsonNull ||
                        (freshValue.isJsonPrimitive && freshValue.asJsonPrimitive.isString && freshValue.asString.isEmpty()) ||
                        (freshValue.isJsonArray && freshValue.asJsonArray.size() == 0)
                if (freshIsBlank) {
                    freshJson.add(key, oldValue)
                }
            }
            val merged = gson.fromJson(freshJson, clazz) ?: fresh
            if (merged is Illust && old is Illust && old.isWebCaptionEmpty && merged.caption.isNullOrEmpty()) {
                merged.copy(isWebCaptionEmpty = true)
            } else {
                merged
            }
        } catch (ex: Exception) {
            fresh
        }

    private fun <ObjectT : ModelObject> findObjectSpec(objClass: KClass<ObjectT>): Int {
        // Class names are not a stable type discriminator: release R8 is allowed to rename
        // Illust/Novel/User, which made simpleName fall through to UNKNOWN and split reads from
        // writes into different ObjectPool keys. Compare class identities so R8 can safely rename
        // the models without changing detail-page behavior.
        return when (objClass) {
            Novel::class -> {
                // 不能跟 Illust 共用类型：插画/小说 ID 各自独立，撞键会让
                // get<Novel> 取到 Illust 直接 ClassCastException。
                ObjectSpec.KNovel
            }

            Illust::class -> {
                ObjectSpec.Illust
            }

            User::class -> {
                ObjectSpec.KUser
            }

            Article::class -> {
                ObjectSpec.ARTICLE
            }

            UserResponse::class -> {
                ObjectSpec.UserProfile
            }

            PlazaPostCacheEntry::class -> {
                ObjectSpec.PLAZA_POST
            }

            else -> {
                ObjectSpec.UNKNOWN
            }
        }
    }
}
