package ceui.pixiv.actionqueue

import kotlin.random.Random
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 调度行为的单测。全部跑在虚拟时间上 —— 「撞 429 冷却 30 秒」这种用例真睡 30 秒是没法测的。
 *
 * 注意不要用 `advanceUntilIdle()`：消费循环是无限的，虚拟时间会一直推下去推不完。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ActionQueueTest {

    private val type = "bookmark"

    private fun request(payload: String, key: String = "illust:1") =
        ActionRequest(type = type, dedupeKey = key, payload = payload)

    /** 关掉抖动，否则退避时长不可预测。 */
    private fun policy(
        minGapMs: Long = 2_000L,
        maxAttempts: Int = 5,
        initialCooldownMs: Long = 30_000L,
        idlePollMs: Long = 60_000L,
        maxStoredActions: Int? = null,
    ) = QueuePolicy(
        minGapMs = minGapMs,
        maxAttempts = maxAttempts,
        initialCooldownMs = initialCooldownMs,
        jitterRatio = 0.0,
        idlePollMs = idlePollMs,
        maxStoredActions = maxStoredActions,
    )

    private fun TestScope.queue(
        store: ActionStore,
        handler: ActionHandler,
        policy: QueuePolicy = policy(),
        gate: suspend () -> Boolean = { true },
        owner: suspend () -> String = { "" },
    ) = ActionQueue(
        store = store,
        handlers = mapOf(type to handler),
        policy = policy,
        clock = { testScheduler.currentTime },
        gate = gate,
        owner = owner,
        scope = backgroundScope,
        random = Random(0),
    )

    @Test
    fun `连续两条动作之间至少隔一个最小间隔`() = runTest {
        val store = FakeActionStore()
        val ranAt = mutableListOf<Long>()
        val q = queue(
            store,
            ActionHandler {
                ranAt += testScheduler.currentTime
                ActionOutcome.Success
            }
        )

        q.enqueueAndWait(request("a", key = "illust:1"))
        q.enqueueAndWait(request("b", key = "illust:2"))
        q.start()
        advanceTimeBy(10_000)

        // 首条立即执行（冷启动不平白等一个间隔），第二条隔 2 秒。
        assertEquals(listOf(0L, 2_000L), ranAt)
    }

    @Test
    fun `同一目标连点只发最后一次意图`() = runTest {
        val store = FakeActionStore()
        val seen = mutableListOf<String>()
        val q = queue(
            store,
            ActionHandler { action ->
                seen += action.payload
                ActionOutcome.Success
            }
        )

        // 收藏 → 取消 → 收藏，三次点击落在同一个 dedupeKey 上。
        q.enqueueAndWait(request("bookmark"))
        q.enqueueAndWait(request("unbookmark"))
        q.enqueueAndWait(request("bookmark-again"))
        q.start()
        advanceTimeBy(10_000)

        assertEquals(listOf("bookmark-again"), seen)
        assertTrue(store.rows.isEmpty())
    }

    @Test
    fun `coalesce 关掉时同一目标的每次点击都保留`() = runTest {
        val store = FakeActionStore()
        val seen = mutableListOf<String>()
        val q = queue(
            store,
            ActionHandler { action ->
                seen += action.payload
                ActionOutcome.Success
            }
        )

        q.enqueueAndWait(request("one").copy(coalesce = false))
        q.enqueueAndWait(request("two").copy(coalesce = false))
        q.start()
        advanceTimeBy(10_000)

        assertEquals(listOf("one", "two"), seen)
    }

    @Test
    fun `撞 429 后整队冷却 而不是只退避失败那条`() = runTest {
        val store = FakeActionStore()
        val ranAt = mutableListOf<Long>()
        var firstCall = true
        val q = queue(
            store,
            ActionHandler {
                ranAt += testScheduler.currentTime
                if (firstCall) {
                    firstCall = false
                    ActionOutcome.Retry(retryAfterMs = 60_000L)
                } else {
                    ActionOutcome.Success
                }
            }
        )

        q.enqueueAndWait(request("a", key = "illust:1"))
        q.enqueueAndWait(request("b", key = "illust:2"))
        q.start()

        advanceTimeBy(30_000)
        // 第一条撞了 429，Retry-After 说等 60 秒 —— 排在后面的第二条也不许发。
        assertEquals(listOf(0L), ranAt)

        advanceTimeBy(31_000)
        // 冷却结束，重试第一条（保持原有排队顺序，不被第二条插队）。
        assertEquals(listOf(0L, 60_000L), ranAt)
    }

    @Test
    fun `ACTION 作用域的重试只推迟这一条 不冻住整队`() = runTest {
        val store = FakeActionStore()
        val ranAt = mutableListOf<Pair<Long, String>>()
        val q = queue(
            store,
            ActionHandler { action ->
                ranAt += testScheduler.currentTime to action.payload
                // 第一条是永远 400 的坏行；它不该把后面别人的收藏一起冻住。
                if (action.payload == "bad") {
                    ActionOutcome.Retry(cause = RuntimeException("HTTP 400"), scope = RetryScope.ACTION)
                } else {
                    ActionOutcome.Success
                }
            }
        )

        q.enqueueAndWait(request("bad", key = "illust:1"))
        q.enqueueAndWait(request("good", key = "illust:2"))
        q.start()
        advanceTimeBy(10_000)

        // 坏行退避 30 秒，好行只等了一个最小间隔 —— 换成整队冷却的话它得等 30 秒。
        assertEquals(listOf(0L to "bad", 2_000L to "good"), ranAt)
        assertEquals(30_000L, store.rows.single().notBefore)
    }

    @Test
    fun `断网不消耗重试预算 网络回来后照常发出`() = runTest {
        val store = FakeActionStore()
        val events = mutableListOf<ActionEvent>()
        var offline = true
        val ranAt = mutableListOf<Long>()
        val q = queue(
            store,
            ActionHandler {
                ranAt += testScheduler.currentTime
                if (offline) {
                    ActionOutcome.Retry(
                        cause = java.io.IOException("no route to host"),
                        countsAsAttempt = false,
                    )
                } else {
                    ActionOutcome.Success
                }
            },
            policy = policy(maxAttempts = 3, initialCooldownMs = 30_000L),
        )
        backgroundScope.launch { q.events.collect { events += it } }

        q.enqueueAndWait(request("a"))
        q.start()

        // 断网 20 分钟：按 maxAttempts=3 早该烧成终态失败了，但一次预算都不该被消耗。
        advanceTimeBy(20 * 60_000L)
        assertTrue("断网期间不该判终态失败", events.none { it is ActionEvent.Failed })
        assertEquals(0, store.rows.single().attempt)
        assertTrue("应当一直在重试", ranAt.size > 3)

        offline = false
        advanceTimeBy(60_000L)
        assertTrue("网络回来后必须真的发出去", store.rows.isEmpty())
        assertEquals(1, events.count { it is ActionEvent.Succeeded })
    }

    @Test
    fun `Retry-After 比指数退避长时以服务端为准`() = runTest {
        val store = FakeActionStore()
        val ranAt = mutableListOf<Long>()
        var calls = 0
        val q = queue(
            store,
            ActionHandler {
                ranAt += testScheduler.currentTime
                calls++
                if (calls == 1) ActionOutcome.Retry(retryAfterMs = 120_000L) else ActionOutcome.Success
            },
            policy = policy(initialCooldownMs = 30_000L),
        )

        q.enqueueAndWait(request("a"))
        q.start()

        advanceTimeBy(60_000)
        assertEquals(listOf(0L), ranAt) // 指数退避只有 30s，但服务端说 120s，听服务端的

        advanceTimeBy(61_000)
        assertEquals(listOf(0L, 120_000L), ranAt)
    }

    @Test
    fun `不可重试的失败不进冷却 也不挡住后面的动作`() = runTest {
        val store = FakeActionStore()
        val ranAt = mutableListOf<Long>()
        val q = queue(
            store,
            ActionHandler { action ->
                ranAt += testScheduler.currentTime
                if (action.payload == "gone") ActionOutcome.Fail("作品已删除") else ActionOutcome.Success
            }
        )

        q.enqueueAndWait(request("gone", key = "illust:1"))
        q.enqueueAndWait(request("ok", key = "illust:2"))
        q.start()
        advanceTimeBy(10_000)

        // 第二条只等了一个节流间隔，没有被 30 秒冷却拖住。
        assertEquals(listOf(0L, 2_000L), ranAt)
        assertEquals(1, store.failedCount(""))
    }

    @Test
    fun `重试次数耗尽后转终态失败并广播 Failed`() = runTest {
        val store = FakeActionStore()
        val events = mutableListOf<ActionEvent>()
        val q = queue(
            store,
            ActionHandler { ActionOutcome.Retry(cause = RuntimeException("boom")) },
            policy = policy(maxAttempts = 3, initialCooldownMs = 1_000L),
        )
        backgroundScope.launch { q.events.collect { events += it } }

        q.enqueueAndWait(request("a"))
        q.start()
        advanceTimeBy(60_000)

        assertEquals(2, events.count { it is ActionEvent.Retrying })
        assertEquals(1, events.count { it is ActionEvent.Failed })
        assertEquals(1, store.failedCount(""))
        assertNull(store.nextRunnable(Long.MAX_VALUE, ""))
    }

    @Test
    fun `冷启动把上次残留的 RUNNING 复位重跑`() = runTest {
        val store = FakeActionStore()
        store.seedRunning(type, "killed-mid-flight")
        val seen = mutableListOf<String>()
        val q = queue(
            store,
            ActionHandler { action ->
                seen += action.payload
                ActionOutcome.Success
            }
        )

        q.start()
        advanceTimeBy(5_000)

        assertEquals(listOf("killed-mid-flight"), seen)
    }

    @Test
    fun `注册表里没有的 type 直接判失败 不会堵住队首`() = runTest {
        val store = FakeActionStore()
        val seen = mutableListOf<String>()
        val q = ActionQueue(
            store = store,
            handlers = mapOf(
                type to ActionHandler { action ->
                    seen += action.payload
                    ActionOutcome.Success
                }
            ),
            policy = policy(),
            clock = { testScheduler.currentTime },
            scope = backgroundScope,
            random = Random(0),
        )

        q.enqueueAndWait(ActionRequest("unknown-type", "x:1", "orphan"))
        q.enqueueAndWait(request("ok", key = "illust:2"))
        q.start()
        advanceTimeBy(10_000)

        assertEquals(listOf("ok"), seen)
        assertEquals(1, store.failedCount(""))
    }

    @Test
    fun `gate 关着时只睡不取 打开后继续`() = runTest {
        val store = FakeActionStore()
        val ranAt = mutableListOf<Long>()
        var loggedIn = false
        val q = queue(
            store,
            ActionHandler {
                ranAt += testScheduler.currentTime
                ActionOutcome.Success
            },
            gate = { loggedIn },
        )

        q.enqueueAndWait(request("a"))
        q.start()
        advanceTimeBy(120_000)
        assertTrue("未登录时不该发请求", ranAt.isEmpty())

        loggedIn = true
        q.kick() // 主动踢一脚唤醒，省得等兜底轮询（注意不是 resume：闸门开了不代表要解除暂停）
        advanceTimeBy(5_000)
        assertEquals(1, ranAt.size)
    }

    @Test
    fun `踢一脚只唤醒循环 不会解除暂停`() = runTest {
        val store = FakeActionStore()
        val ranAt = mutableListOf<Long>()
        val q = queue(
            store,
            ActionHandler {
                ranAt += testScheduler.currentTime
                ActionOutcome.Success
            }
        )

        q.enqueueAndWait(request("a"))
        q.pause()
        q.start()
        advanceTimeBy(120_000)
        assertTrue("暂停期间不该发请求", ranAt.isEmpty())

        // 网络回来 / 登录完成走的就是 kick 这条路。它只该唤醒循环重新评估一次，
        // 绝不能顺手把用户主动按下的暂停解除掉 —— 否则一次网络抖动就把暂停开关废了。
        q.kick()
        advanceTimeBy(120_000)
        assertTrue("kick 不该解除暂停", ranAt.isEmpty())
        assertTrue(q.isPaused.value)

        q.resume()
        advanceTimeBy(5_000)
        assertEquals(1, ranAt.size)
    }

    @Test
    fun `手动重试把终态失败的行重新排队`() = runTest {
        val store = FakeActionStore()
        var shouldFail = true
        val ranAt = mutableListOf<Long>()
        val q = queue(
            store,
            ActionHandler {
                ranAt += testScheduler.currentTime
                if (shouldFail) ActionOutcome.Fail("nope") else ActionOutcome.Success
            }
        )

        q.enqueueAndWait(request("a"))
        q.start()
        advanceTimeBy(5_000)
        assertEquals(1, store.failedCount(""))

        shouldFail = false
        assertEquals(1, q.retryAllFailed())
        advanceTimeBy(5_000)

        assertEquals(2, ranAt.size)
        assertEquals(0, store.failedCount(""))
        assertTrue(store.rows.isEmpty())
    }

    @Test
    fun `再点一次不会把正在退避的重试预算清零`() = runTest {
        val store = FakeActionStore()
        val q = queue(
            store,
            ActionHandler { ActionOutcome.Retry(cause = RuntimeException("boom")) },
            policy = policy(maxAttempts = 3, initialCooldownMs = 1_000L),
        )

        q.enqueueAndWait(request("a"))
        q.start()
        advanceTimeBy(100)
        assertEquals(1, store.rows.single().attempt)

        // 用户看红心没动，又点了一次。合并掉的那条已经失败过一次，新行必须继承 ——
        // 否则 attempt 永远回到 0，这条动作到不了 maxAttempts，既不回滚也不提示。
        q.enqueueAndWait(request("a-again"))

        val row = store.rows.single()
        assertEquals("a-again", row.payload)
        assertEquals(1, row.attempt)
        assertEquals(1_000L, row.notBefore)
    }

    @Test
    fun `存储层抛异常不会杀死消费循环`() = runTest {
        val store = FakeActionStore()
        val errors = mutableListOf<String>()
        val ranAt = mutableListOf<Long>()
        val q = ActionQueue(
            store = store,
            handlers = mapOf(
                type to ActionHandler {
                    ranAt += testScheduler.currentTime
                    ActionOutcome.Success
                }
            ),
            policy = policy(),
            clock = { testScheduler.currentTime },
            scope = backgroundScope,
            random = Random(0),
            onError = { message, _ -> errors += message },
        )

        q.enqueueAndWait(request("a"))
        store.failWith = { IllegalStateException("disk full") }
        q.start()
        advanceTimeBy(5_000)
        assertTrue("读库炸了不该有动作被执行", ranAt.isEmpty())
        assertTrue("应当上报存储故障", errors.isNotEmpty())

        // 磁盘腾出来之后，消费者必须还活着 —— 否则这个进程剩下的时间里所有收藏
        // 都只写了乐观状态、永远发不出去。
        store.failWith = null
        advanceTimeBy(120_000)
        assertEquals(1, ranAt.size)
    }

    @Test
    fun `整队冷却跨进程恢复 不会重启后原地重撞限流`() = runTest {
        val store = FakeActionStore()
        val ranAt = mutableListOf<Long>()
        // 上个进程撞了 429，冷却到 50 秒；它没来得及给这两条排 notBefore 就被系统回收了。
        store.seedCooldown(50_000L)
        store.seedPending(type, "a", key = "illust:1")
        store.seedPending(type, "b", key = "illust:2")
        val q = queue(
            store,
            ActionHandler {
                ranAt += testScheduler.currentTime
                ActionOutcome.Success
            }
        )

        q.start()
        advanceTimeBy(30_000)
        assertTrue("冷却还没过就不许发", ranAt.isEmpty())

        advanceTimeBy(25_000)
        // 冷却到点才放行，随后照常按最小间隔一条条发。
        assertEquals(listOf(50_000L, 52_000L), ranAt)
    }

    @Test
    fun `墙钟错乱写下的离谱冷却在启动时被钳掉并写回库`() = runTest {
        val store = FakeActionStore()
        val ranAt = mutableListOf<Long>()
        // 上个进程在一个偏前的墙钟（RTC 失效的设备开机常见）下撞了 429，落库的截止时刻是一年后；
        // 随后 NTP 把时钟校回来。不钳的话 now < cooldownUntilMs 从此恒真，而清零冷却又要靠
        // 「某条动作执行成功」—— 队列就静默停摆到用户重装为止。
        store.seedCooldown(365L * 24 * 60 * 60 * 1000L)
        store.seedPending(type, "a", key = "illust:1")
        val q = queue(
            store,
            ActionHandler {
                ranAt += testScheduler.currentTime
                ActionOutcome.Success
            }
        )

        q.start()
        advanceTimeBy(100)

        // 钳完必须写回库：只改内存的话下次冷启动会照着坏值再钳一轮，白冻到进程结束。
        val ceiling = policy().maxPossibleCooldownMs
        assertEquals(ceiling, store.cooldownUntilMs)
        assertTrue("钳完之前照旧不许发", ranAt.isEmpty())

        advanceTimeBy(ceiling)
        assertEquals(listOf(ceiling), ranAt)
    }

    @Test
    fun `落在上限之内的冷却原样恢复 不被钳短`() = runTest {
        val store = FakeActionStore()
        val ranAt = mutableListOf<Long>()
        // 服务端 Retry-After 说等 20 分钟，进程随即被系统回收 —— 这是合法值，一秒都不许削。
        val legit = 20 * 60_000L
        store.seedCooldown(legit)
        store.seedPending(type, "a", key = "illust:1")
        val q = queue(
            store,
            ActionHandler {
                ranAt += testScheduler.currentTime
                ActionOutcome.Success
            }
        )

        q.start()
        advanceTimeBy(legit - 1_000)
        assertTrue("合法冷却没到点就不许发", ranAt.isEmpty())

        advanceTimeBy(2_000)
        assertEquals(listOf(legit), ranAt)
    }

    @Test
    fun `失败时若同目标还压着更新的意图 则标记为已被顶替`() = runTest {
        val store = FakeActionStore()
        val events = mutableListOf<ActionEvent.Failed>()
        val q = queue(
            store,
            ActionHandler { action ->
                if (action.payload == "old") ActionOutcome.Fail("gone") else ActionOutcome.Success
            }
        )
        backgroundScope.launch {
            q.events.collect { if (it is ActionEvent.Failed) events += it }
        }

        q.enqueueAndWait(request("old").copy(coalesce = false))
        q.enqueueAndWait(request("new").copy(coalesce = false))
        q.start()
        advanceTimeBy(10_000)

        // 收藏→取消→收藏之后当前值和失败那条恰好相等，比值判断会误回滚；
        // 判据只能是「同 dedupeKey 上还有没有待执行的行」。
        assertEquals(1, events.size)
        assertTrue("同目标还有 PENDING，UI 不该回滚", events.single().supersededByPending)
    }

    @Test
    fun `队列只发当前账号的行`() = runTest {
        val store = FakeActionStore()
        val seen = mutableListOf<String>()
        var uid = "B"
        val q = queue(
            store,
            ActionHandler { action ->
                seen += action.payload
                ActionOutcome.Success
            },
            owner = { uid },
        )

        // A 退登前排下的收藏，绝不该用 B 的 token 发出去。
        store.seedPending(type, "A-bookmark", key = "illust:1", owner = "A")
        q.start()
        advanceTimeBy(120_000)
        assertTrue(seen.isEmpty())

        uid = "A"
        q.kick()
        advanceTimeBy(5_000)
        assertEquals(listOf("A-bookmark"), seen)
    }

    @Test
    fun `离谱的 Retry-After 按上限采信 不会把队列冻到进程结束`() = runTest {
        val store = FakeActionStore()
        val q = queue(
            store,
            ActionHandler {
                ActionOutcome.Retry(retryAfterMs = 86_400_000L) // 服务端说等一天
            }
        )

        q.enqueueAndWait(request("a"))
        q.start()
        advanceTimeBy(100)

        assertEquals(QueuePolicy().maxRetryAfterMs, store.rows.single().notBefore)
    }

    @Test
    fun `连点的入队顺序等于调用顺序`() = runTest {
        val store = FakeActionStore()
        val seen = mutableListOf<String>()
        val q = queue(
            store,
            ActionHandler { action ->
                seen += action.payload
                ActionOutcome.Success
            }
        )

        // 走 fire-and-forget 的 enqueue（UI 实际用的那条路），合并之后必须留下最后一次意图。
        q.enqueue(request("bookmark"))
        q.enqueue(request("unbookmark"))
        q.enqueue(request("bookmark-again"))
        q.start()
        advanceTimeBy(10_000)

        assertEquals(listOf("bookmark-again"), seen)
    }

    @Test
    fun `终态失败裁剪只删除当前 owner 最旧的记录`() = runTest {
        val store = FakeActionStore()
        repeat(5) { index ->
            val id = store.enqueue(request("mine-$index", key = "mine:$index"), 0L, "mine")
            store.markFailed(id, "failed")
        }
        val other = store.enqueue(request("other", key = "other:1"), 0L, "other")
        store.markFailed(other, "failed")
        val q = queue(store, ActionHandler { ActionOutcome.Success }, owner = { "mine" })

        assertEquals(3, q.pruneFailed(2))
        assertEquals(2, q.failedCount())
        assertEquals(1, store.failedCount("other"))
        assertEquals(listOf("mine-3", "mine-4"), store.rows.filter { it.owner == "mine" }.map { it.payload })
    }

    @Test
    fun `全状态容量上限裁掉最旧积压但保留 RUNNING`() = runTest {
        val store = FakeActionStore()
        store.seedRunning(type, "in-flight")
        val pruned = mutableListOf<Int>()
        val q = ActionQueue(
            store = store,
            handlers = mapOf(type to ActionHandler { ActionOutcome.Success }),
            policy = policy(maxStoredActions = 3),
            clock = { testScheduler.currentTime },
            gate = { false },
            scope = backgroundScope,
            random = Random(0),
            onCapacityPruned = { pruned += it },
        )

        repeat(4) { index ->
            q.enqueueAndWait(request("pending-$index", key = "item:$index"))
        }

        assertEquals(3, store.rows.size)
        assertEquals(FakeActionStore.Status.RUNNING, store.rows.first().status)
        assertEquals(listOf("in-flight", "pending-2", "pending-3"), store.rows.map { it.payload })
        assertEquals(2, pruned.sum())
    }

    @Test
    fun `有容量上限的队列也限制尚未落库的内存通道`() = runTest {
        val store = FakeActionStore()
        val dropped = mutableListOf<Int>()
        val q = ActionQueue(
            store = store,
            handlers = mapOf(type to ActionHandler { ActionOutcome.Success }),
            policy = policy(maxStoredActions = 3),
            clock = { testScheduler.currentTime },
            gate = { false },
            scope = backgroundScope,
            random = Random(0),
            onCapacityPruned = { dropped += it },
        )

        repeat(5) { index ->
            q.enqueue(request("queued-$index", key = "queued:$index"))
        }
        advanceTimeBy(1_000L)

        assertEquals(listOf("queued-0", "queued-1", "queued-2"), store.rows.map { it.payload })
        assertEquals(2, dropped.sum())
    }

    @Test
    fun `终态写库和首次归还都失败时 RUNNING 在进程内自动复活`() = runTest {
        val backing = FakeActionStore()
        var failDeleteOnce = true
        var failReleaseOnce = true
        val flaky = object : ActionStore by backing {
            override suspend fun delete(id: Long) {
                if (failDeleteOnce) {
                    failDeleteOnce = false
                    throw IllegalStateException("delete failed")
                }
                backing.delete(id)
            }

            override suspend fun releaseToPending(id: Long) {
                if (failReleaseOnce) {
                    failReleaseOnce = false
                    throw IllegalStateException("release failed")
                }
                backing.releaseToPending(id)
            }
        }
        val errors = mutableListOf<String>()
        var calls = 0
        val q = ActionQueue(
            store = flaky,
            handlers = mapOf(
                type to ActionHandler {
                    calls++
                    ActionOutcome.Success
                }
            ),
            policy = policy(minGapMs = 0L, idlePollMs = 1_000L),
            clock = { testScheduler.currentTime },
            scope = backgroundScope,
            random = Random(0),
            onError = { message, _ -> errors += message },
        )

        q.enqueueAndWait(request("idempotent-event"))
        q.start()
        advanceTimeBy(5_000L)

        assertEquals(2, calls)
        assertTrue(backing.rows.isEmpty())
        assertTrue(errors.any { it.startsWith("persist outcome failed") })
        assertTrue(errors.any { it.startsWith("release RUNNING action failed") })
    }

    @Test
    fun `动作终态已落库时后续元数据失败不会把它复活`() = runTest {
        val backing = FakeActionStore().apply { seedCooldown(-1L) }
        var failCooldownSaveOnce = true
        val flaky = object : ActionStore by backing {
            override suspend fun saveCooldownUntilMs(untilMs: Long) {
                if (failCooldownSaveOnce) {
                    failCooldownSaveOnce = false
                    throw IllegalStateException("cooldown save failed")
                }
                backing.saveCooldownUntilMs(untilMs)
            }
        }
        val errors = mutableListOf<String>()
        var calls = 0
        val q = ActionQueue(
            store = flaky,
            handlers = mapOf(
                type to ActionHandler {
                    calls++
                    ActionOutcome.Success
                }
            ),
            policy = policy(minGapMs = 0L, idlePollMs = 1_000L),
            clock = { testScheduler.currentTime },
            scope = backgroundScope,
            random = Random(0),
            onError = { message, _ -> errors += message },
        )

        q.enqueueAndWait(request("already-finalized"))
        q.start()
        advanceTimeBy(5_000L)

        assertEquals(1, calls)
        assertTrue(backing.rows.isEmpty())
        assertTrue(errors.none { it.startsWith("persist outcome failed") })
    }

    @Test
    fun `clearPending 撤掉排队的动作 正在执行的那条照常跑完`() = runTest {
        val store = FakeActionStore()
        val ran = mutableListOf<String>()
        val q = queue(
            store,
            ActionHandler { action ->
                kotlinx.coroutines.delay(5_000)
                ran += action.payload
                ActionOutcome.Success
            }
        )

        q.enqueueAndWait(request("a", key = "illust:1"))
        q.enqueueAndWait(request("b", key = "illust:2"))
        q.enqueueAndWait(request("c", key = "illust:3"))
        q.start()
        advanceTimeBy(1_000)

        assertEquals(2, q.clearPending())
        advanceTimeBy(30_000)

        assertEquals(listOf("a"), ran)
        assertTrue(store.rows.isEmpty())
    }

    @Test
    fun `Succeeded 携带 supersededByPending 标记以防旧成功结果覆盖新意图`() = runTest {
        val store = FakeActionStore()
        val events = mutableListOf<ActionEvent.Succeeded>()
        val q = queue(store, ActionHandler { ActionOutcome.Success })
        backgroundScope.launch {
            q.events.collect { if (it is ActionEvent.Succeeded) events += it }
        }

        q.enqueueAndWait(request("old").copy(coalesce = false))
        q.enqueueAndWait(request("new").copy(coalesce = false))
        q.start()
        advanceTimeBy(10_000)

        assertEquals(2, events.size)
        assertTrue("第一条成功时还有新意图压着", events[0].supersededByPending)
        assertTrue("第二条成功时已无更新的待执行意图", !events[1].supersededByPending)
    }

    @Test
    fun `异步 enqueue 仍在通道未落库时，在途动作成功也能感知 supersededByPending`() = runTest {
        val store = FakeActionStore()
        val events = mutableListOf<ActionEvent.Succeeded>()
        lateinit var q: ActionQueue
        var injectedNew = false
        q = queue(
            store,
            ActionHandler { action ->
                if (action.payload == "old" && !injectedNew) {
                    injectedNew = true
                    // 模拟 UI 线程在旧请求即将返回时调用 fire-and-forget enqueue：
                    // 此时 "new" 仅进入 enqueueRequests 通道，尚未写入 store。
                    q.enqueue(request("new"))
                }
                ActionOutcome.Success
            },
        )
        backgroundScope.launch {
            q.events.collect { if (it is ActionEvent.Succeeded) events += it }
        }

        q.enqueue(request("old"))
        q.start()
        advanceTimeBy(10_000)

        assertEquals(2, events.size)
        assertEquals("old", events[0].action.payload)
        assertTrue("通道中已有同目标新意图，旧成功必须标记为 supersededByPending", events[0].supersededByPending)
        assertEquals("new", events[1].action.payload)
        assertTrue("最后一条成功不应被自身误判为 supersededByPending", !events[1].supersededByPending)
        assertTrue("最后一条完成后无更新意图", !q.hasNewerIntent(events[1].action))
    }

    @Test
    fun `hasNewerIntent 在旧成功发出后收到新入队时立即可见`() = runTest {
        val store = FakeActionStore()
        val events = mutableListOf<ActionEvent.Succeeded>()
        val q = queue(store, ActionHandler { ActionOutcome.Success })
        backgroundScope.launch {
            q.events.collect { if (it is ActionEvent.Succeeded) events += it }
        }

        q.enqueue(request("old"))
        q.start()
        advanceTimeBy(1_000)

        assertEquals(1, events.size)
        val oldAction = events.single().action
        assertTrue(!events.single().supersededByPending)
        assertTrue(!q.hasNewerIntent(oldAction))

        // 模拟事件已发出但主线程反馈尚未落地前，用户再次点击
        q.enqueue(request("new"))
        assertTrue("尚在通道中时 hasNewerIntent 必须立刻返回 true", q.hasNewerIntent(oldAction))

        // 落库后（即使仍处于 2 秒冷却期未执行）也必须继续返回 true
        advanceTimeBy(500)
        assertTrue("落库后 hasNewerIntent 仍应通过行 id 判定为 true", q.hasNewerIntent(oldAction))
    }
}
