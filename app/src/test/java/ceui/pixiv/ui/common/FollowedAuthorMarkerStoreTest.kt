package ceui.pixiv.ui.common

import ceui.loxia.User
import ceui.pixiv.communication.EventSource
import ceui.pixiv.events.ContentReactionChanged
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [FollowedAuthorMarkerStore] 的状态优先级、开关闸门、不可信来源与切号隔离测试（#1417）。
 */
class FollowedAuthorMarkerStoreTest {

    private class FakeReactionSource : EventSource<ContentReactionChanged> {
        private val flow = MutableSharedFlow<ContentReactionChanged>(extraBufferCapacity = 8)
        override val events: SharedFlow<ContentReactionChanged> = flow
        fun emit(event: ContentReactionChanged) {
            flow.tryEmit(event)
        }
    }

    private fun user(id: Long, followed: Boolean? = null): User =
        User(id = id, is_followed = followed)

    @Test
    fun `开关关闭或作者为自己时恒返回 false`() {
        var enabled = false
        val store = FollowedAuthorMarkerStore(
            isEnabled = { enabled },
            isMirrorEnabled = { true },
            currentUidProvider = { 100L },
            trustedPoolFollowState = { true },
            reactionEvents = null,
            loadMirrorIds = { listOf(100L, 200L) },
        )

        assertFalse(store.isFollowedAuthor(user(200L, followed = true), trustAuthorField = true))

        enabled = true
        assertFalse(store.isFollowedAuthor(user(100L, followed = true), trustAuthorField = true))
        assertFalse(store.isFollowedAuthor(null, trustAuthorField = true))
        assertTrue(store.isFollowedAuthor(user(200L, followed = true), trustAuthorField = true))
    }

    @Test
    fun `优先级：会话覆写大于 ObjectPool 大于条目字段大于镜像兜底`() {
        val poolState = mutableMapOf<Long, Boolean>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val store = FollowedAuthorMarkerStore(
                isEnabled = { true },
                isMirrorEnabled = { true },
                currentUidProvider = { 100L },
                trustedPoolFollowState = { poolState[it] },
                reactionEvents = null,
                loadMirrorIds = { listOf(300L, 400L) },
                scope = scope,
            )
            store.ensureStarted()

            // 仅命中镜像兜底（trustAuthorField=false 忽略条目自带 is_followed）
            assertTrue(store.isFollowedAuthor(user(300L, followed = false), trustAuthorField = false))
            assertFalse(store.isFollowedAuthor(user(500L, followed = true), trustAuthorField = false))

            // trustAuthorField=true 时可采信条目字段
            assertTrue(store.isFollowedAuthor(user(500L, followed = true), trustAuthorField = true))
            assertFalse(store.isFollowedAuthor(user(300L, followed = false), trustAuthorField = true))

            // ObjectPool 可信态压过条目字段
            poolState[500L] = false
            assertFalse(store.isFollowedAuthor(user(500L, followed = true), trustAuthorField = true))
            poolState[300L] = true
            assertTrue(store.isFollowedAuthor(user(300L, followed = false), trustAuthorField = true))

            // 会话内刚发生的取关/关注压过 ObjectPool 与镜像
            val revBefore = store.revision.value
            store.onUserFollowChanged(300L, followed = false)
            assertFalse(store.isFollowedAuthor(user(300L, followed = true), trustAuthorField = true))
            assertTrue(store.revision.value > revBefore)

            store.onUserFollowChanged(500L, followed = true)
            assertTrue(store.isFollowedAuthor(user(500L, followed = false), trustAuthorField = false))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `切换账号立即隔离旧会话覆写与旧账号镜像快照`() {
        var uid = 100L
        val mirrorByUid = mapOf(
            100L to listOf(201L),
            200L to listOf(202L),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val store = FollowedAuthorMarkerStore(
                isEnabled = { true },
                isMirrorEnabled = { true },
                currentUidProvider = { uid },
                trustedPoolFollowState = { null },
                reactionEvents = null,
                loadMirrorIds = { mirrorByUid[it].orEmpty() },
                scope = scope,
            )
            store.ensureStarted()
            store.onUserFollowChanged(999L, followed = true)
            assertTrue(store.isFollowedAuthor(user(201L), trustAuthorField = false))
            assertTrue(store.isFollowedAuthor(user(999L), trustAuthorField = false))

            // 切到账号 200：旧覆写 999 与旧镜像 201 立刻失效，加载新镜像 202
            uid = 200L
            assertFalse(store.isFollowedAuthor(user(999L), trustAuthorField = false))
            assertFalse(store.isFollowedAuthor(user(201L), trustAuthorField = false))
            assertTrue(store.isFollowedAuthor(user(202L), trustAuthorField = false))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `收到进程内 UserFollow 事件时实时更新并递增 revision`() {
        val reactions = FakeReactionSource()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val store = FollowedAuthorMarkerStore(
                isEnabled = { true },
                isMirrorEnabled = { false },
                currentUidProvider = { 100L },
                trustedPoolFollowState = { null },
                reactionEvents = reactions,
                loadMirrorIds = { emptyList() },
                scope = scope,
            )
            store.ensureStarted()
            assertFalse(store.isFollowedAuthor(user(777L, followed = false), trustAuthorField = true))

            val rev0 = store.revision.value
            reactions.emit(ContentReactionChanged.UserFollow(777L, active = true))
            assertTrue(store.isFollowedAuthor(user(777L, followed = false), trustAuthorField = true))
            assertTrue(store.revision.value > rev0)

            val rev1 = store.revision.value
            reactions.emit(ContentReactionChanged.UserFollow(777L, active = false))
            assertFalse(store.isFollowedAuthor(user(777L, followed = true), trustAuthorField = true))
            assertTrue(store.revision.value > rev1)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `中途打开开关首次查询自动拉起事件订阅`() {
        var enabled = false
        val reactions = FakeReactionSource()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val store = FollowedAuthorMarkerStore(
                isEnabled = { enabled },
                isMirrorEnabled = { false },
                currentUidProvider = { 100L },
                trustedPoolFollowState = { null },
                reactionEvents = reactions,
                loadMirrorIds = { emptyList() },
                scope = scope,
            )
            // 关闭状态下未调用 ensureStarted()
            assertFalse(store.isFollowedAuthor(user(888L, followed = false), trustAuthorField = true))

            // 用户去设置页开启开关后，首次查询即自动拉起事件订阅
            enabled = true
            assertFalse(store.isFollowedAuthor(user(888L, followed = false), trustAuthorField = true))
            reactions.emit(ContentReactionChanged.UserFollow(888L, active = true))
            assertTrue(store.isFollowedAuthor(user(888L, followed = false), trustAuthorField = true))
        } finally {
            scope.cancel()
        }
    }
}
