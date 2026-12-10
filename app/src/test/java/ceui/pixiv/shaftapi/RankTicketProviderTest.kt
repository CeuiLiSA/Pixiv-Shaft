package ceui.pixiv.shaftapi

import ceui.pixiv.ui.usage.EntitlementSnapshot
import ceui.pixiv.ui.usage.MembershipTier
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RankTicketProviderTest {

    /** 单调时钟（模拟 SystemClock.elapsedRealtime）。 */
    private var monotonicNow = 10_000_000L

    /** 墙钟（模拟 System.currentTimeMillis），单测里故意可与服务端偏差以验证免疫墙钟漂移。 */
    private var wallNow = 1_700_000_000_000L
    private var uid = 9527L
    private var planExpiresAt: Long? = 1_702_592_000_000L
    private var snapshot = EntitlementSnapshot(MembershipTier.PRO, rankGateEnabled = true)
    private val fetches = AtomicInteger()
    private var respond: (Int, Long) -> RankTicketResponse = { n, _ ->
        ticket("t$n", ttlSec = 30 * 60L, expiresAt = wallNow + 30 * 60_000L)
    }

    private fun ticket(value: String?, ttlSec: Long? = null, expiresAt: Long? = null) =
        RankTicketResponse(
            ticket = value,
            tier = if (value == null) PLAN_FREE else PLAN_PRO,
            expiresAt = expiresAt,
            ttlSec = ttlSec,
        )

    private fun provider(isLite: Boolean = false) = RankTicketProvider(
        entitlement = { snapshot },
        planExpiresAt = { planExpiresAt },
        loggedInUid = { uid },
        isLite = isLite,
        fetchTicket = { fetchedUid -> respond(fetches.incrementAndGet(), fetchedUid) },
        clock = { monotonicNow },
        wallClock = { wallNow },
    )

    @Test
    fun `no network when logged out, lite, locally free, or PRO viewing MAX rank`() {
        val p = provider()
        uid = 0L
        assertNull(p.currentTicket(MembershipTier.PRO))
        uid = 9527L
        snapshot = EntitlementSnapshot(MembershipTier.FREE, rankGateEnabled = true)
        assertNull(p.currentTicket(MembershipTier.PRO))
        assertNull(p.renewAfterRejection(MembershipTier.PRO, null))
        // PRO 档访问 MAX 榜：本地已明确不够档位，不取票也不传 PRO 票
        snapshot = EntitlementSnapshot(MembershipTier.PRO, rankGateEnabled = true)
        assertNull(p.currentTicket(MembershipTier.MAX))
        assertNull(p.renewAfterRejection(MembershipTier.MAX, null))
        snapshot = EntitlementSnapshot(MembershipTier.MAX, rankGateEnabled = true)
        assertNull(provider(isLite = true).currentTicket(MembershipTier.PRO))
        assertEquals(0, fetches.get())
    }

    @Test
    fun `gate disabled by server still fetches for MAX ranks because server signs max for such uids`() {
        snapshot = EntitlementSnapshot(MembershipTier.FREE, rankGateEnabled = false)
        assertEquals("t1", provider().currentTicket(MembershipTier.MAX))
    }

    @Test
    fun `caches until five minutes before expiry then refreshes using monotonic ttlSec`() {
        val p = provider()
        // 即使墙钟比服务端慢 2 小时，ttlSec 走单调时钟仍精确 30 分钟后过期、25 分钟刷新
        respond = { n, _ -> ticket("t$n", ttlSec = 30 * 60L, expiresAt = wallNow + 150 * 60_000L) }
        assertEquals("t1", p.currentTicket(MembershipTier.PRO))
        monotonicNow += 24 * 60_000L
        assertEquals("t1", p.currentTicket(MembershipTier.PRO))
        assertEquals(1, fetches.get())
        monotonicNow += 2 * 60_000L // 距过期 4 分钟
        assertEquals("t2", p.currentTicket(MembershipTier.PRO))
        assertEquals(2, fetches.get())
    }

    @Test
    fun `fallback without ttlSec caps skewed wall clock to MAX_FALLBACK_TTL_MS`() {
        val p = provider()
        // 老服务端无 ttlSec 且手机时钟慢 2 小时：仍必须被封顶在 30 分钟，不能缓存 2.5 小时
        respond = { n, _ -> ticket("t$n", ttlSec = null, expiresAt = wallNow + 150 * 60_000L) }
        assertEquals("t1", p.currentTicket(MembershipTier.PRO))
        monotonicNow += 26 * 60_000L
        assertEquals("t2", p.currentTicket(MembershipTier.PRO))
        assertEquals(2, fetches.get())
    }

    @Test
    fun `account switch, tier change, and same-tier renewal force a new ticket`() {
        val p = provider()
        assertEquals("t1", p.currentTicket(MembershipTier.PRO))
        uid = 1L
        assertEquals("t2", p.currentTicket(MembershipTier.PRO))
        snapshot = EntitlementSnapshot(MembershipTier.MAX, rankGateEnabled = true)
        assertEquals("t3", p.currentTicket(MembershipTier.MAX))
        assertEquals("t3", p.currentTicket(MembershipTier.PRO)) // MAX 票复用给 PRO 榜
        assertEquals(3, fetches.get())

        // 同档续费（ownedExpiresAt 延长）必须立即作废之前的无票退避缓存
        respond = { _, _ -> ticket(null) }
        planExpiresAt = 1_702_600_000_000L
        assertNull(p.currentTicket(MembershipTier.MAX))
        assertEquals(4, fetches.get())
        respond = { n, _ -> ticket("t$n", ttlSec = 30 * 60L) }
        planExpiresAt = 1_705_200_000_000L // 续费后到期时间推进
        assertEquals("t5", p.currentTicket(MembershipTier.MAX))
        assertEquals(5, fetches.get())
    }

    @Test
    fun `account switch mid-fetch discards stale response instead of poisoning previous account scope`() {
        val p = provider()
        val fetchedUids = mutableListOf<Long>()
        respond = { n, fetchedUid ->
            fetchedUids += fetchedUid
            if (n == 1) {
                // 请求期间主线程切换到账号 B：返回结果必须丢弃，不得写入账号 A 的缓存
                uid = 8888L
                ticket(null)
            } else {
                ticket("t$n", ttlSec = 30 * 60L)
            }
        }
        assertNull(p.currentTicket(MembershipTier.PRO))
        assertEquals(listOf(9527L), fetchedUids)

        // 切回账号 A 时，账号 A 不能被刚才切号期间的 null 锁进 5 分钟退避
        uid = 9527L
        assertEquals("t2", p.currentTicket(MembershipTier.PRO))
        assertEquals(listOf(9527L, 9527L), fetchedUids)
    }

    @Test
    fun `failure keeps an unexpired ticket and backs off`() {
        val p = provider()
        assertEquals("t1", p.currentTicket(MembershipTier.PRO))
        respond = { _, _ -> throw IOException("offline") }
        monotonicNow += 26 * 60_000L // 进入刷新窗口
        assertEquals("t1", p.currentTicket(MembershipTier.PRO))
        assertEquals("t1", p.currentTicket(MembershipTier.PRO))
        assertEquals(2, fetches.get()) // 退避期内不再打签发接口
        monotonicNow += 5 * 60_000L // 旧票过期
        assertNull(p.currentTicket(MembershipTier.PRO))
    }

    @Test
    fun `failure without a previous ticket yields null and never throws`() {
        respond = { _, _ -> throw IllegalStateException("boom") }
        val p = provider()
        assertNull(p.currentTicket(MembershipTier.PRO))
        assertNull(p.currentTicket(MembershipTier.PRO))
        assertEquals(1, fetches.get())
        monotonicNow += RankTicketProvider.FAILURE_RETRY_MS
        assertNull(p.currentTicket(MembershipTier.PRO))
        assertEquals(2, fetches.get())
    }

    @Test
    fun `server says free means no header and a delayed re-check`() {
        respond = { _, _ -> ticket(null) }
        val p = provider()
        assertNull(p.currentTicket(MembershipTier.PRO))
        assertNull(p.currentTicket(MembershipTier.PRO))
        assertEquals(1, fetches.get())
        monotonicNow += RankTicketProvider.NO_TICKET_RETRY_MS
        assertNull(p.currentTicket(MembershipTier.PRO))
        assertEquals(2, fetches.get())
    }

    @Test
    fun `short lived ticket is not refetched on every request`() {
        respond = { n, _ -> ticket("t$n", ttlSec = 2 * 60L) }
        val p = provider()
        assertEquals("t1", p.currentTicket(MembershipTier.PRO))
        monotonicNow += 30_000L
        assertEquals("t1", p.currentTicket(MembershipTier.PRO))
        assertEquals(1, fetches.get())
    }

    @Test
    fun `renew after rejection fetches once and dedupes concurrent rejections`() {
        val p = provider()
        assertEquals("t1", p.currentTicket(MembershipTier.PRO))
        monotonicNow += 60_000L
        assertEquals("t2", p.renewAfterRejection(MembershipTier.PRO, "t1"))
        // 另一个带着 t1 的请求同时被拒：直接拿已换好的 t2
        assertEquals("t2", p.renewAfterRejection(MembershipTier.PRO, "t1"))
        assertEquals(2, fetches.get())
        // 刚换的 t2 立刻又被拒：不再打签发接口
        assertNull(p.renewAfterRejection(MembershipTier.PRO, "t2"))
        assertEquals(2, fetches.get())
    }

    @Test
    fun `renew returning the same rejected ticket means no retry`() {
        respond = { _, _ -> ticket("same", ttlSec = 30 * 60L) }
        val p = provider()
        assertEquals("same", p.currentTicket(MembershipTier.PRO))
        monotonicNow += 60_000L
        assertNull(p.renewAfterRejection(MembershipTier.PRO, "same"))
    }

    @Test
    fun `failed renew drops the rejected ticket`() {
        val p = provider()
        assertEquals("t1", p.currentTicket(MembershipTier.PRO))
        monotonicNow += 60_000L
        respond = { _, _ -> throw IOException("offline") }
        assertNull(p.renewAfterRejection(MembershipTier.PRO, "t1"))
        assertNull(p.currentTicket(MembershipTier.PRO))
    }

    @Test
    fun `invalidate forces a refetch`() {
        val p = provider()
        assertEquals("t1", p.currentTicket(MembershipTier.PRO))
        p.invalidate()
        assertEquals("t2", p.currentTicket(MembershipTier.PRO))
    }

    @Test
    fun `concurrent callers share a single fetch`() {
        val release = CountDownLatch(1)
        respond = { n, _ ->
            release.await(5, TimeUnit.SECONDS)
            ticket("t$n", ttlSec = 30 * 60L)
        }
        val p = provider()
        val pool = Executors.newFixedThreadPool(8)
        try {
            val results = (1..8).map { pool.submit<String?> { p.currentTicket(MembershipTier.PRO) } }
            Thread.sleep(100)
            release.countDown()
            results.forEach { assertEquals("t1", it.get(5, TimeUnit.SECONDS)) }
            assertEquals(1, fetches.get())
        } finally {
            pool.shutdownNow()
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
        }
    }
}
