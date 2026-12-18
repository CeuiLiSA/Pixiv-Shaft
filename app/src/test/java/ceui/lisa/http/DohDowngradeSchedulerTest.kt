package ceui.lisa.http

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DohDowngradeSchedulerTest {

    private class FakeTimerScheduler : DohDowngradeScheduler.TimerScheduler {
        data class Entry(
            val id: Int,
            val triggerAtMs: Long,
            val task: Runnable,
            var cancelled: Boolean = false,
        )

        var nowMs: Long = 0L
        private var nextId = 1
        val entries = mutableListOf<Entry>()

        override fun schedule(delayMs: Long, task: Runnable): DohDowngradeScheduler.TimerHandle {
            val entry = Entry(nextId++, nowMs + delayMs, task)
            entries.add(entry)
            return object : DohDowngradeScheduler.TimerHandle {
                override fun cancel() {
                    entry.cancelled = true
                }
            }
        }

        fun advanceTo(targetMs: Long) {
            nowMs = targetMs
            while (true) {
                val due = entries
                    .filter { !it.cancelled && it.triggerAtMs <= nowMs }
                    .minByOrNull { it.triggerAtMs }
                    ?: break
                due.cancelled = true
                due.task.run()
            }
        }

        fun activeTriggerTimes(): List<Long> =
            entries.filter { !it.cancelled }.map { it.triggerAtMs }.sorted()
    }

    @Test
    fun `all timed out enables downgrade and runs periodic probe every 10 minutes`() {
        val timer = FakeTimerScheduler()
        var probeCount = 0
        var shouldRecover = false
        var recoveredCount = 0

        val scheduler = DohDowngradeScheduler(
            timerScheduler = timer,
            shouldRunProbe = { true },
            probeRunner = {
                probeCount++
                shouldRecover
            },
            onRecovered = { recoveredCount++ },
        )

        scheduler.onAllTimedOut()
        assertTrue(scheduler.isDowngraded)
        assertEquals(listOf(10 * 60_000L), timer.activeTriggerTimes())

        // 10 分钟后触发第一次探测，仍超时 -> 保持降级并安排下一个 10 分钟
        timer.advanceTo(10 * 60_000L)
        assertEquals(1, probeCount)
        assertTrue(scheduler.isDowngraded)
        assertEquals(listOf(20 * 60_000L), timer.activeTriggerTimes())

        // 20 分钟后恢复成功 -> 解除降级并取消后续定时
        shouldRecover = true
        timer.advanceTo(20 * 60_000L)
        assertEquals(2, probeCount)
        assertFalse(scheduler.isDowngraded)
        assertEquals(1, recoveredCount)
        assertTrue(timer.activeTriggerTimes().isEmpty())
    }

    @Test
    fun `network change schedules 10s probe and resets 10 minute periodic timer`() {
        val timer = FakeTimerScheduler()
        var probeCount = 0

        val scheduler = DohDowngradeScheduler(
            timerScheduler = timer,
            shouldRunProbe = { true },
            probeRunner = {
                probeCount++
                false
            },
        )

        scheduler.onAllTimedOut()
        assertEquals(listOf(10 * 60_000L), timer.activeTriggerTimes())

        // 第 8 分钟发生网络变化：应安排 8m+10s 的探测，并把 10 分钟定时重置为 8m+10m=18m
        timer.nowMs = 8 * 60_000L
        scheduler.onNetworkChanged()
        assertEquals(
            listOf(8 * 60_000L + 10_000L, 18 * 60_000L),
            timer.activeTriggerTimes(),
        )

        // 到 8m+10s 触发静默探测（仍失败）；10 分钟定时器仍在 18m，不会在原 10m 触发
        timer.advanceTo(8 * 60_000L + 10_000L)
        assertEquals(1, probeCount)
        assertEquals(listOf(18 * 60_000L), timer.activeTriggerTimes())

        timer.advanceTo(10 * 60_000L)
        assertEquals(1, probeCount)

        timer.advanceTo(18 * 60_000L)
        assertEquals(2, probeCount)
    }

    @Test
    fun `background stops all probes and foreground resumes periodic schedule`() {
        val timer = FakeTimerScheduler()
        var probeCount = 0

        val scheduler = DohDowngradeScheduler(
            timerScheduler = timer,
            shouldRunProbe = { true },
            probeRunner = {
                probeCount++
                false
            },
        )

        scheduler.onAllTimedOut()
        assertEquals(listOf(10 * 60_000L), timer.activeTriggerTimes())

        // 切到后台：取消所有计划中的探测
        scheduler.onBackground()
        assertFalse(scheduler.isForeground)
        assertTrue(timer.activeTriggerTimes().isEmpty())

        // 后台期间即便网络变化或时间推进也不探测
        timer.nowMs = 20 * 60_000L
        scheduler.onNetworkChanged()
        assertTrue(timer.activeTriggerTimes().isEmpty())
        assertEquals(0, probeCount)

        // 回到前台且仍处于降级态：重新安排 10 分钟探测
        scheduler.onForeground()
        assertTrue(scheduler.isForeground)
        assertEquals(listOf(30 * 60_000L), timer.activeTriggerTimes())
    }

    @Test
    fun `starting in background does not schedule probes until foreground`() {
        val timer = FakeTimerScheduler()
        var probeCount = 0

        val scheduler = DohDowngradeScheduler(
            timerScheduler = timer,
            shouldRunProbe = { true },
            probeRunner = {
                probeCount++
                false
            },
            initialForeground = false,
        )

        scheduler.onAllTimedOut()
        assertTrue(scheduler.isDowngraded)
        assertFalse(scheduler.isForeground)
        assertTrue(timer.activeTriggerTimes().isEmpty())

        scheduler.onNetworkChanged()
        assertTrue(timer.activeTriggerTimes().isEmpty())

        timer.advanceTo(30 * 60_000L)
        assertEquals(0, probeCount)

        scheduler.onForeground()
        assertEquals(listOf(40 * 60_000L), timer.activeTriggerTimes())
    }

    @Test
    fun `stale timer firing after network change does not orphan new handle or double schedule`() {
        val timer = FakeTimerScheduler()
        var probeCount = 0

        val scheduler = DohDowngradeScheduler(
            timerScheduler = timer,
            shouldRunProbe = { true },
            probeRunner = {
                probeCount++
                false
            },
        )

        scheduler.onAllTimedOut()
        val stalePeriodicTask = timer.entries.single().task

        // 模拟旧定时回调已出队待抢锁，此时网络变化取消旧任务并排入新定时
        timer.nowMs = 8 * 60_000L
        scheduler.onNetworkChanged()
        assertEquals(
            listOf(8 * 60_000L + 10_000L, 18 * 60_000L),
            timer.activeTriggerTimes(),
        )

        // 旧定时回调晚一步进入 runProbe：必须直接忽略，不能抹掉新句柄或重复排期
        stalePeriodicTask.run()
        assertEquals(0, probeCount)
        assertEquals(
            listOf(8 * 60_000L + 10_000L, 18 * 60_000L),
            timer.activeTriggerTimes(),
        )

        // 退到后台应能完整取消所有活跃句柄，不留孤儿定时器
        scheduler.onBackground()
        assertTrue(timer.activeTriggerTimes().isEmpty())
    }

    @Test
    fun `in-flight probe finishing after reset does not trigger recovery or clear newer downgrade`() {
        val timer = FakeTimerScheduler()
        val probeStarted = CountDownLatch(1)
        val allowProbeFinish = CountDownLatch(1)
        var recoveredCount = 0

        val scheduler = DohDowngradeScheduler(
            timerScheduler = timer,
            shouldRunProbe = { true },
            probeRunner = {
                probeStarted.countDown()
                allowProbeFinish.await(5, TimeUnit.SECONDS)
                true
            },
            onRecovered = { recoveredCount++ },
        )

        scheduler.onAllTimedOut()
        val periodicEntry = timer.entries.single()
        periodicEntry.cancelled = true

        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit(periodicEntry.task)
            assertTrue(probeStarted.await(5, TimeUnit.SECONDS))

            // 探测在途期间用户修改设置触发 reset，且新配置再次触发全超时降级
            scheduler.reset()
            assertFalse(scheduler.isDowngraded)
            scheduler.onAllTimedOut()
            assertTrue(scheduler.isDowngraded)
            val activeBeforeFinish = timer.activeTriggerTimes()
            assertEquals(1, activeBeforeFinish.size)

            allowProbeFinish.countDown()
            future.get(5, TimeUnit.SECONDS)

            // 旧代际探测返回 true 不得回调 onRecovered 或清除新降级
            assertEquals(0, recoveredCount)
            assertTrue(scheduler.isDowngraded)
            assertEquals(activeBeforeFinish, timer.activeTriggerTimes())
        } finally {
            allowProbeFinish.countDown()
            executor.shutdownNow()
        }
    }
}
