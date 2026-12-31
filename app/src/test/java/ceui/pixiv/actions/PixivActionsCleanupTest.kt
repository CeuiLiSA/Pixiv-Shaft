package ceui.pixiv.actions

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.lifecycle.MutableLiveData
import ceui.lisa.activities.Shaft
import ceui.lisa.utils.Settings
import ceui.loxia.Tag
import ceui.loxia.User
import ceui.pixiv.actionqueue.ActionEvent
import ceui.pixiv.actionqueue.ActionHandler
import ceui.pixiv.actionqueue.ActionOutcome
import ceui.pixiv.actionqueue.ActionQueue
import ceui.pixiv.actionqueue.ActionRequest
import ceui.pixiv.actionqueue.ActionStore
import ceui.pixiv.actionqueue.Clock
import ceui.pixiv.actionqueue.PendingAction
import ceui.pixiv.actionqueue.QueuePolicy
import ceui.pixiv.actionqueue.StoredAction
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.api.model.AccountResponse
import ceui.pixiv.api.model.Illust
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.communication.CommunicationScope
import ceui.pixiv.db.discovery.ProfileManager
import ceui.pixiv.db.discovery.UserProfile
import ceui.pixiv.db.mirror.BookmarkMirrorService
import ceui.pixiv.db.mirror.MirrorContentType
import ceui.pixiv.events.AppEventBus
import ceui.pixiv.events.EventReporter
import ceui.pixiv.services.ServicesProvider
import ceui.pixiv.session.SessionManager
import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.lang.reflect.Proxy

/**
 * 校验批量清理失效作品 / 失效关注直接复用既有 [PixivActionQueue]，并强制走 5 秒冷却间隔
 * （[PixivActions.BULK_CLEANUP_GAP_MS]），不会一股脑连发请求。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class PixivActionsCleanupTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var store: InMemoryActionStore
    private lateinit var actionQueue: ActionQueue
    private lateinit var pixivActionQueue: PixivActionQueue
    private val executedAtMs = mutableListOf<Pair<String, Long>>()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        Shaft.sGson = Gson()
        Shaft.sSettings = Settings()
        FollowVisibility.clearAll()
        executedAtMs.clear()
    }

    @After
    fun tearDown() {
        if (::actionQueue.isInitialized) actionQueue.stop()
        FollowVisibility.clearAll()
        Dispatchers.resetMain()
    }

    private fun installTestHost(
        testScope: TestScope,
        owner: suspend () -> String = { "" },
        userFollowHandler: ActionHandler? = null,
    ) {
        val app = RuntimeEnvironment.getApplication()
        store = InMemoryActionStore()
        val fakeClock = Clock { testScope.testScheduler.currentTime }
        val recorder = ActionHandler { action ->
            executedAtMs += action.dedupeKey to fakeClock.nowMs()
            ActionOutcome.Success
        }
        actionQueue = ActionQueue(
            store = store,
            handlers = mapOf(
                PixivActionTypes.ILLUST_BOOKMARK to recorder,
                PixivActionTypes.NOVEL_BOOKMARK to recorder,
                PixivActionTypes.USER_FOLLOW to (userFollowHandler ?: recorder),
            ),
            // 生产主队列默认最小间隔 2 秒；批量清理必须靠 ActionRequest.gapMs 抬到 5 秒。
            policy = QueuePolicy(minGapMs = 2_000L, idlePollMs = 60_000L),
            clock = fakeClock,
            owner = owner,
            scope = testScope.backgroundScope,
        )
        val appEventBus = AppEventBus(CommunicationScope())
        val analytics = Analytics(app)
        val profileManager = ProfileManager(app)
        val eventReporter = EventReporter()
        val mirror = BookmarkMirrorService(app)
        pixivActionQueue = PixivActionQueue(app, profileManager, eventReporter, mirror, analytics)
        ReflectionHelpers.setField(pixivActionQueue, "queue", actionQueue)

        val services = Proxy.newProxyInstance(
            ServicesProvider::class.java.classLoader,
            arrayOf(ServicesProvider::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getPixivActionQueue" -> pixivActionQueue
                "getAnalytics" -> analytics
                "getAppEventBus" -> appEventBus
                "getBookmarkMirror" -> mirror
                else -> error("unexpected service call: ${method.name}")
            }
        } as ServicesProvider
        val wrapped = object : ContextWrapper(app), ServicesProvider by services {
            override fun getApplicationContext(): Context = this
        }
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", wrapped)
    }

    @Test
    fun `bulk invalid illust cleanup enqueues with 5s gap and executes strictly one every 5 seconds`() =
        runTest(dispatcher) {
            installTestHost(this)
            actionQueue.start()
            runCurrent()

            val count = PixivActions.cleanupInvalidItems(
                MirrorContentType.ILLUST,
                listOf(101L, 102L, 101L, 0L, 103L),
            )
            assertEquals(3, count)
            runCurrent()

            // 入队载荷校验：取消收藏 + skipMetaFetch + 5 秒间隔
            assertEquals(3, store.enqueuedRequests.size)
            store.enqueuedRequests.forEach { req ->
                assertEquals(PixivActionTypes.ILLUST_BOOKMARK, req.type)
                assertEquals(5_000L, req.gapMs)
                val payload = Gson().fromJson(req.payload, BookmarkPayload::class.java)
                assertFalse(payload.bookmark)
                assertTrue(payload.skipMetaFetch)
            }

            // 第 1 条立刻执行（0ms），第 2 条必须等满 5000ms，第 3 条等满 10000ms
            assertEquals(listOf("illust_bookmark:101" to 0L), executedAtMs)

            advanceTimeBy(4_999L)
            runCurrent()
            assertEquals("不足 5 秒不得发第 2 条", 1, executedAtMs.size)

            advanceTimeBy(1L)
            runCurrent()
            assertEquals(
                listOf("illust_bookmark:101" to 0L, "illust_bookmark:102" to 5_000L),
                executedAtMs,
            )

            advanceTimeBy(5_000L)
            runCurrent()
            assertEquals(
                listOf(
                    "illust_bookmark:101" to 0L,
                    "illust_bookmark:102" to 5_000L,
                    "illust_bookmark:103" to 10_000L,
                ),
                executedAtMs,
            )
            actionQueue.stop()
        }

    @Test
    fun `bulk invalid following cleanup enqueues unfollows with 5s cooldown`() = runTest(dispatcher) {
        installTestHost(this)
        actionQueue.start()
        runCurrent()

        val count = PixivActions.cleanupInvalidItems(MirrorContentType.USER, listOf(201L, 202L))
        assertEquals(2, count)
        runCurrent()

        assertEquals(2, store.enqueuedRequests.size)
        store.enqueuedRequests.forEach { req ->
            assertEquals(PixivActionTypes.USER_FOLLOW, req.type)
            assertEquals(5_000L, req.gapMs)
            val payload = Gson().fromJson(req.payload, FollowPayload::class.java)
            assertFalse(payload.follow)
            assertTrue(payload.skipMetaFetch)
        }

        assertEquals(listOf("user_follow:201" to 0L), executedAtMs)
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(
            listOf("user_follow:201" to 0L, "user_follow:202" to 5_000L),
            executedAtMs,
        )
        assertEquals(40, PixivActions.estimatedQueueSeconds(8))
        actionQueue.stop()
    }

    @Test
    fun `user follow Succeeded re-syncs ObjectPool and FollowVisibility unless superseded`() =
        runTest(dispatcher) {
            installTestHost(this)
            ReflectionHelpers.setField(pixivActionQueue, "feedbackScope", backgroundScope)
            ReflectionHelpers.callInstanceMethod<Unit>(
                pixivActionQueue,
                "observeFailures",
                ReflectionHelpers.ClassParameter.from(ActionQueue::class.java, actionQueue),
            )
            val userId = 990_001L
            // 模拟池里先被并发旧读请求写回 false、且本地可见性也被清空
            ceui.pixiv.cache.ObjectPool.updateUser(ceui.loxia.User(id = userId, name = "stale", is_followed = false))
            FollowVisibility.clearLocal(userId)

            val followPayload = Shaft.sGson.toJson(
                FollowPayload(
                    userId = userId,
                    follow = true,
                    restrict = ceui.lisa.utils.Params.TYPE_PRIVATE,
                    skipMetaFetch = true,
                )
            )
            actionQueue.enqueueAndWait(
                ActionRequest(
                    type = PixivActionTypes.USER_FOLLOW,
                    dedupeKey = "${PixivActionTypes.USER_FOLLOW}:$userId",
                    payload = followPayload,
                )
            )
            actionQueue.start()
            runCurrent()

            assertEquals(true, ceui.pixiv.cache.ObjectPool.current<ceui.loxia.User>(userId)?.is_followed)
            assertTrue(FollowVisibility.isPrivate(userId))

            // 若同目标还有更新的取消关注意图压在队列里，旧关注成功不得覆盖本地状态
            val unfollowPayload = Shaft.sGson.toJson(
                FollowPayload(
                    userId = userId,
                    follow = false,
                    restrict = ceui.lisa.utils.Params.TYPE_PUBLIC,
                    skipMetaFetch = true,
                )
            )
            actionQueue.enqueueAndWait(
                ActionRequest(
                    type = PixivActionTypes.USER_FOLLOW,
                    dedupeKey = "${PixivActionTypes.USER_FOLLOW}:$userId",
                    payload = followPayload,
                    coalesce = false,
                )
            )
            actionQueue.enqueueAndWait(
                ActionRequest(
                    type = PixivActionTypes.USER_FOLLOW,
                    dedupeKey = "${PixivActionTypes.USER_FOLLOW}:$userId",
                    payload = unfollowPayload,
                    coalesce = false,
                )
            )
            ceui.pixiv.cache.ObjectPool.unFollowUser(userId)
            FollowVisibility.writeLocal(userId, null)
            advanceTimeBy(2_000L)
            runCurrent()
            // 第一条 follow=true 成功时 supersededByPending=true，不该把池翻回 true
            assertEquals(false, ceui.pixiv.cache.ObjectPool.current<ceui.loxia.User>(userId)?.is_followed)
            assertFalse(FollowVisibility.isPrivate(userId))

            advanceTimeBy(2_000L)
            runCurrent()
            assertEquals(false, ceui.pixiv.cache.ObjectPool.current<ceui.loxia.User>(userId)?.is_followed)
            actionQueue.stop()
        }

    @Test
    fun `user follow Succeeded without cached User updates follow state without polluting ObjectPool User entry`() =
        runTest(dispatcher) {
            installTestHost(this)
            ReflectionHelpers.setField(pixivActionQueue, "feedbackScope", backgroundScope)
            ReflectionHelpers.callInstanceMethod<Unit>(
                pixivActionQueue,
                "observeFailures",
                ReflectionHelpers.ClassParameter.from(ActionQueue::class.java, actionQueue),
            )
            val userId = 990_002L
            assertNull(ceui.pixiv.cache.ObjectPool.current<ceui.loxia.User>(userId))

            val followPayload = Shaft.sGson.toJson(
                FollowPayload(
                    userId = userId,
                    follow = true,
                    restrict = ceui.lisa.utils.Params.TYPE_PRIVATE,
                    skipMetaFetch = true,
                )
            )
            actionQueue.enqueueAndWait(
                ActionRequest(
                    type = PixivActionTypes.USER_FOLLOW,
                    dedupeKey = "${PixivActionTypes.USER_FOLLOW}:$userId",
                    payload = followPayload,
                )
            )
            actionQueue.start()
            runCurrent()

            assertEquals(true, ceui.pixiv.cache.ObjectPool.currentUserFollowed(userId))
            assertTrue(FollowVisibility.isPrivate(userId))
            assertNull("不得向 ObjectPool 注入无昵称空壳 User", ceui.pixiv.cache.ObjectPool.current<ceui.loxia.User>(userId))
            actionQueue.stop()
        }

    @Test
    fun `user follow Succeeded does not overwrite newer intent enqueued via async channel while in flight`() =
        runTest(dispatcher) {
            val userId = 990_003L
            val dedupeKey = "${PixivActionTypes.USER_FOLLOW}:$userId"
            val followPayload = Shaft.sGson.toJson(
                FollowPayload(
                    userId = userId,
                    follow = true,
                    restrict = ceui.lisa.utils.Params.TYPE_PRIVATE,
                    skipMetaFetch = true,
                )
            )
            val unfollowPayload = Shaft.sGson.toJson(
                FollowPayload(
                    userId = userId,
                    follow = false,
                    restrict = ceui.lisa.utils.Params.TYPE_PUBLIC,
                    skipMetaFetch = true,
                )
            )
            var injectedUnfollow = false
            installTestHost(
                testScope = this,
                userFollowHandler = ActionHandler { action ->
                    val payload = Shaft.sGson.fromJson(action.payload, FollowPayload::class.java)
                    if (payload.follow && !injectedUnfollow) {
                        injectedUnfollow = true
                        // 模拟旧关注请求刚要完成时，主线程立刻触发了取关（乐观改池 + 异步入队）
                        FollowVisibility.writeLocal(userId, null)
                        ceui.pixiv.cache.ObjectPool.unFollowUser(userId)
                        actionQueue.enqueue(
                            ActionRequest(
                                type = PixivActionTypes.USER_FOLLOW,
                                dedupeKey = dedupeKey,
                                payload = unfollowPayload,
                            )
                        )
                    }
                    ActionOutcome.Success
                },
            )
            ReflectionHelpers.setField(pixivActionQueue, "feedbackScope", backgroundScope)
            ReflectionHelpers.callInstanceMethod<Unit>(
                pixivActionQueue,
                "observeFailures",
                ReflectionHelpers.ClassParameter.from(ActionQueue::class.java, actionQueue),
            )

            ceui.pixiv.cache.ObjectPool.updateUser(
                ceui.loxia.User(id = userId, name = "artist", is_followed = true)
            )
            FollowVisibility.writeLocal(userId, ceui.lisa.utils.Params.TYPE_PRIVATE)
            actionQueue.enqueue(
                ActionRequest(
                    type = PixivActionTypes.USER_FOLLOW,
                    dedupeKey = dedupeKey,
                    payload = followPayload,
                )
            )
            actionQueue.start()
            runCurrent()

            // 旧关注在 0ms 成功，但取关已在途（需等 2s 间隔才发），本地态不得被旧成功翻回 true
            assertEquals(false, ceui.pixiv.cache.ObjectPool.current<ceui.loxia.User>(userId)?.is_followed)
            assertFalse(FollowVisibility.isPrivate(userId))

            advanceTimeBy(2_000L)
            runCurrent()
            assertEquals(false, ceui.pixiv.cache.ObjectPool.current<ceui.loxia.User>(userId)?.is_followed)
            assertFalse(FollowVisibility.isPrivate(userId))
            actionQueue.stop()
        }

    @Test
    fun `stale Succeeded event with supersededByPending false still skips writeback when newer intent arrived before Main report`() =
        runTest(dispatcher) {
            installTestHost(this)
            val userId = 990_005L
            val dedupeKey = "${PixivActionTypes.USER_FOLLOW}:$userId"
            val followPayload = Shaft.sGson.toJson(
                FollowPayload(
                    userId = userId,
                    follow = true,
                    restrict = ceui.lisa.utils.Params.TYPE_PRIVATE,
                    skipMetaFetch = true,
                )
            )
            val unfollowPayload = Shaft.sGson.toJson(
                FollowPayload(
                    userId = userId,
                    follow = false,
                    restrict = ceui.lisa.utils.Params.TYPE_PUBLIC,
                    skipMetaFetch = true,
                )
            )
            val followId = actionQueue.enqueueAndWait(
                ActionRequest(
                    type = PixivActionTypes.USER_FOLLOW,
                    dedupeKey = dedupeKey,
                    payload = followPayload,
                )
            )
            val staleSucceeded = ceui.pixiv.actionqueue.ActionEvent.Succeeded(
                action = PendingAction(
                    id = followId,
                    type = PixivActionTypes.USER_FOLLOW,
                    dedupeKey = dedupeKey,
                    payload = followPayload,
                    attempt = 0,
                    owner = "",
                ),
                supersededByPending = false,
            )

            // 模拟旧事件刚以 supersededByPending=false 发出、但切到主线程前用户又点了取关
            ceui.pixiv.cache.ObjectPool.updateUser(
                ceui.loxia.User(id = userId, name = "artist", is_followed = false)
            )
            FollowVisibility.writeLocal(userId, null)
            actionQueue.enqueue(
                ActionRequest(
                    type = PixivActionTypes.USER_FOLLOW,
                    dedupeKey = dedupeKey,
                    payload = unfollowPayload,
                )
            )

            reportSuccess(staleSucceeded)

            assertEquals(false, ceui.pixiv.cache.ObjectPool.current<ceui.loxia.User>(userId)?.is_followed)
            assertFalse(FollowVisibility.isPrivate(userId))
            actionQueue.stop()
        }

    private suspend fun reportSuccess(event: ActionEvent.Succeeded) {
        val reportMethod = PixivActionQueue::class.java.getDeclaredMethod(
            "report",
            ActionEvent.Succeeded::class.java,
            kotlin.coroutines.Continuation::class.java,
        ).apply { isAccessible = true }
        kotlinx.coroutines.suspendCancellableCoroutine<Unit> { cont ->
            val result = reportMethod.invoke(pixivActionQueue, event, cont)
            if (result !== kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED) {
                cont.resumeWith(Result.success(Unit))
            }
        }
    }

    @Test
    fun `late bookmark and follow confirmations only update the owning profile`() = runTest(dispatcher) {
        installTestHost(this)
        val accounts = SessionManager.loggedInAccount as MutableLiveData<AccountResponse>
        val previous = accounts.value
        try {
            accounts.value = AccountResponse(access_token = "test", user = User(id = 2002L))
            val manager = ReflectionHelpers.getField<ProfileManager>(pixivActionQueue, "profileManager")
            val baseline = UserProfile(
                emptyMap(),
                emptyMap(),
                emptySet(),
                emptySet(),
                emptySet(),
                emptyList(),
                emptyList(),
                0.05f
            )
            manager.observeAccounts { baseline }
            val workId = 990_011L
            val authorId = 990_012L
            ObjectPool.updateIllust(Illust(id = workId, title = "sample", tags = listOf(Tag(name = "ocean"))))
            val bookmark = BookmarkPayload(workId, true, "public", skipMetaFetch = true)
            val follow = FollowPayload(authorId, true, "public", skipMetaFetch = true)
            suspend fun deliver(owner: String, type: String, payload: Any) {
                val action = PendingAction(1L, type, "$type:old", Shaft.sGson.toJson(payload), 0, owner)
                reportSuccess(ActionEvent.Succeeded(action, supersededByPending = false))
            }

            deliver("1001", PixivActionTypes.ILLUST_BOOKMARK, bookmark)
            deliver("1001", PixivActionTypes.USER_FOLLOW, follow)
            assertEquals(baseline, manager.cached())

            deliver("2002", PixivActionTypes.ILLUST_BOOKMARK, bookmark)
            deliver("2002", PixivActionTypes.USER_FOLLOW, follow)
            val updated = requireNotNull(manager.cached())
            assertTrue("ocean" in updated.tagScores)
            assertTrue(authorId in updated.authorScores)
            deliver("1001", PixivActionTypes.USER_FOLLOW, follow.copy(follow = false))
            assertEquals(updated, manager.cached())
        } finally {
            accounts.value = previous
        }
    }

    @Test
    fun `user follow Succeeded from another account owner does not pollute current session`() =
        runTest(dispatcher) {
            installTestHost(this, owner = { "1001" })
            ReflectionHelpers.setField(pixivActionQueue, "feedbackScope", backgroundScope)
            ReflectionHelpers.callInstanceMethod<Unit>(
                pixivActionQueue,
                "observeFailures",
                ReflectionHelpers.ClassParameter.from(ActionQueue::class.java, actionQueue),
            )
            val userId = 990_004L
            val followPayload = Shaft.sGson.toJson(
                FollowPayload(
                    userId = userId,
                    follow = true,
                    restrict = ceui.lisa.utils.Params.TYPE_PRIVATE,
                    skipMetaFetch = true,
                )
            )
            val visibilityPayload = Shaft.sGson.toJson(
                FollowPayload(
                    userId = userId,
                    follow = true,
                    restrict = ceui.lisa.utils.Params.TYPE_PRIVATE,
                    visibilityOnly = true,
                    skipMetaFetch = true,
                )
            )
            actionQueue.enqueueAndWait(
                ActionRequest(
                    type = PixivActionTypes.USER_FOLLOW,
                    dedupeKey = "${PixivActionTypes.USER_FOLLOW}:$userId",
                    payload = followPayload,
                    coalesce = false,
                )
            )
            actionQueue.enqueueAndWait(
                ActionRequest(
                    type = PixivActionTypes.USER_FOLLOW,
                    dedupeKey = "${PixivActionTypes.USER_FOLLOW}:$userId",
                    payload = visibilityPayload,
                    coalesce = false,
                )
            )
            actionQueue.start()
            advanceTimeBy(4_000L)
            runCurrent()

            // SessionManager 未登录（owner != "1001"）：旧账号的在途成功不得污染当前会话状态
            assertNull(ceui.pixiv.cache.ObjectPool.currentUserFollowed(userId))
            assertNull(ceui.pixiv.cache.ObjectPool.current<ceui.loxia.User>(userId))
            assertFalse(FollowVisibility.isPrivate(userId))
            actionQueue.stop()
        }

    private class InMemoryActionStore : ActionStore {
        private data class Row(
            val id: Long,
            val request: ActionRequest,
            val owner: String,
            var status: String = "PENDING",
            var attempt: Int = 0,
            var notBeforeMs: Long = 0L,
        )

        private var nextId = 1L
        private val rows = mutableListOf<Row>()
        private var cooldownUntilMs = 0L
        val enqueuedRequests = mutableListOf<ActionRequest>()

        override suspend fun enqueue(request: ActionRequest, nowMs: Long, owner: String): Long {
            enqueuedRequests += request
            if (request.coalesce) {
                rows.removeAll { it.owner == owner && it.status == "PENDING" && it.request.dedupeKey == request.dedupeKey }
            }
            val id = nextId++
            rows += Row(id = id, request = request, owner = owner)
            return id
        }

        override suspend fun nextRunnable(nowMs: Long, owner: String): StoredAction? =
            rows.firstOrNull { it.owner == owner && it.status == "PENDING" && it.notBeforeMs <= nowMs }?.let {
                StoredAction(
                    action = PendingAction(
                        id = it.id,
                        type = it.request.type,
                        dedupeKey = it.request.dedupeKey,
                        payload = it.request.payload,
                        attempt = it.attempt,
                        owner = it.owner,
                    ),
                    gapMs = it.request.gapMs,
                )
            }

        override suspend fun earliestNotBeforeMs(owner: String): Long? =
            rows.filter { it.owner == owner && it.status == "PENDING" }.minOfOrNull { it.notBeforeMs }

        override suspend fun markRunning(id: Long) {
            rows.firstOrNull { it.id == id }?.status = "RUNNING"
        }

        override suspend fun releaseToPending(id: Long) {
            rows.firstOrNull { it.id == id }?.status = "PENDING"
        }

        override suspend fun rescheduleForRetry(id: Long, notBeforeMs: Long, incrementAttempt: Boolean) {
            rows.firstOrNull { it.id == id }?.let {
                it.status = "PENDING"
                it.notBeforeMs = notBeforeMs
                if (incrementAttempt) it.attempt++
            }
        }

        override suspend fun markFailed(id: Long, reason: String) {
            rows.firstOrNull { it.id == id }?.status = "FAILED"
        }

        override suspend fun delete(id: Long) {
            rows.removeAll { it.id == id }
        }

        override suspend fun resurrectRunning(): Int {
            var count = 0
            rows.forEach {
                if (it.status == "RUNNING") {
                    it.status = "PENDING"
                    count++
                }
            }
            return count
        }

        override suspend fun hasPending(dedupeKey: String, owner: String, excludeId: Long): Boolean =
            rows.any { it.owner == owner && it.status == "PENDING" && it.request.dedupeKey == dedupeKey && it.id != excludeId }

        override suspend fun retryAllFailed(nowMs: Long, owner: String): Int = 0
        override suspend fun clearFailed(owner: String): Int = 0
        override suspend fun clearPending(owner: String): Int {
            val before = rows.size
            rows.removeAll { it.owner == owner && it.status == "PENDING" }
            return before - rows.size
        }

        override suspend fun pruneFailed(owner: String, keepLatest: Int): Int = 0
        override suspend fun pruneToMaxRows(owner: String, maxRows: Int): Int = 0
        override suspend fun pendingCount(owner: String): Int =
            rows.count { it.owner == owner && it.status == "PENDING" }

        override suspend fun failedCount(owner: String): Int =
            rows.count { it.owner == owner && it.status == "FAILED" }

        override suspend fun loadCooldownUntilMs(): Long = cooldownUntilMs
        override suspend fun saveCooldownUntilMs(untilMs: Long) {
            cooldownUntilMs = untilMs
        }
    }
}
