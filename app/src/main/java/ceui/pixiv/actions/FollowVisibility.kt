package ceui.pixiv.actions

import android.os.Looper
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import ceui.lisa.utils.Params
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import java.util.concurrent.ConcurrentHashMap

/**
 * 关注的**可见性**（公开 / 私人）——与 [ceui.pixiv.cache.ObjectPool] 的 `User.is_followed`
 * 共同组成关注态单一真源（合并订阅入口见 [ceui.pixiv.cache.ObjectPool.observeFollowState]）。
 *
 * 只存可见性，两个写入者优先级写死在类型里：
 *  - [writeLocal]：用户在本机点出来的，最高优先级；
 *  - [writeRemote]：`user/follow/detail` 的服务端快照，**本地写过就自动丢弃**。
 *
 * 丢弃的理由是时序而不是信任：那个快照是进画师主页时发出的一次性请求，它回来时有两种情况已经
 * 过期 —— 用户在响应回来之前就点了关注（长按一秒，网络往返通常更久），或者关注请求还压在
 * [PixivActionQueue] 里没发出去（限流 / 冷却 / 断网），服务端压根还不知道。本地态会被队列一路送
 * 到服务端，终态失败还会回滚并改回这里，所以本地动过就以本地为准。
 *
 * **守卫内建在 [writeRemote] 里，不外露**：调用点没有「记得检查」这回事，也就漏不掉。
 * 账号切换或登出时经 [clearAll] 清空，避免上一账号的可见性残留污染下一账号。
 */
object FollowVisibility {

    /** 未关注：可见性不适用。用空串而不是 null，因为 ConcurrentHashMap 不收 null。 */
    private const val NONE = ""

    /** [clearAll] 时发出的哨兵值：表示整表已按账号切换清空。 */
    const val ALL_USERS_CLEARED = -1L

    private val localRestrict = ConcurrentHashMap<Long, String>()
    private val remoteRestrict = ConcurrentHashMap<Long, String>()

    private val _changesFlow = MutableSharedFlow<Long>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /**
     * 刚变过可见性的 userId（主原语，线程安全，任意线程可写）。
     *
     * [ALL_USERS_CLEARED] 表示账号切换 / 登出导致全表清空。
     */
    val changesFlow: SharedFlow<Long> = _changesFlow.asSharedFlow()

    private val _changes = MutableLiveData<Long>()

    /**
     * 兼容老观察者的 LiveData 视图（内部自动区分主线程 setValue / 后台 postValue）。
     * 新代码请直接订阅 [changesFlow]、[observeIsPrivate] 或 [ceui.pixiv.cache.ObjectPool.observeFollowState]。
     */
    val changes: LiveData<Long> = _changes

    /** 观察单个用户的「是否悄悄关注」真值；订阅即发当前值并按变化去重推送。 */
    fun observeIsPrivate(userId: Long): Flow<Boolean> =
        changesFlow
            .filter { it == userId || it == ALL_USERS_CLEARED }
            .map { isPrivate(userId) }
            .onStart { emit(isPrivate(userId)) }
            .distinctUntilChanged()

    /**
     * 用户在本机做出的关注 / 取关。[restrict] 传 null 表示取关（可见性不再适用）。
     *
     * 必须在触发 UI 重绘的那次写入（[ceui.pixiv.cache.ObjectPool] 的 `is_followed`）**之前**调用 ——
     * 不是靠约定，而是靠调用位置：它在 [PixivActions.setUserFollow] 的开头，比
     * `writeUserFollowLocally` 整个函数都早。
     */
    fun writeLocal(userId: Long, restrict: String?) {
        localRestrict[userId] = restrict ?: NONE
        notifyChanged(userId)
    }

    /**
     * 队列判这次关注 / 取关终态失败并回滚了：本地这次操作作废，可见性一并退回「不知道」，
     * 让下一次 `user/follow/detail` 能重新填。
     */
    fun clearLocal(userId: Long) {
        localRestrict.remove(userId)
        remoteRestrict.remove(userId)
        notifyChanged(userId)
    }

    /** `user/follow/detail` 下发的可见性。本地写过就静默丢弃（见类注释）。 */
    fun writeRemote(userId: Long, restrict: String?) {
        if (localRestrict.containsKey(userId)) return
        val fresh = restrict ?: NONE
        if (remoteRestrict.put(userId, fresh) == fresh) return // 值没变就别惊动 UI
        notifyChanged(userId)
    }

    /** 账号切换或退出登录时清空上一账号遗留的可见性状态。 */
    fun clearAll() {
        val hadEntries = localRestrict.isNotEmpty() || remoteRestrict.isNotEmpty()
        localRestrict.clear()
        remoteRestrict.clear()
        if (hadEntries) {
            notifyChanged(ALL_USERS_CLEARED)
        }
    }

    /** 这个用户当前是不是「悄悄关注中」。本地优先，其次服务端，都没有就当公开。 */
    fun isPrivate(userId: Long): Boolean =
        (localRestrict[userId] ?: remoteRestrict[userId]) == Params.TYPE_PRIVATE

    private fun notifyChanged(userId: Long) {
        _changesFlow.tryEmit(userId)
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        val isMain = mainLooper == null || Looper.myLooper() == mainLooper
        if (isMain) {
            try {
                _changes.value = userId
            } catch (_: Exception) {
                _changes.postValue(userId)
            }
        } else {
            _changes.postValue(userId)
        }
    }
}
