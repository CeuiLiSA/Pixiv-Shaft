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

    private var now = 1_700_000_000_000L
    private var uid = 9527L
    private var snapshot = EntitlementSnapshot(MembershipTier.PRO, rankGateEnabled = true)
    private val fetches = AtomicInteger()
    private var respond: (Int) -> RankTicketResponse = { n -> ticket("t$n", now + 30 * 60_000L) }

    private fun ticket(value: String?, expiresAt: Long?) =
        RankTicketResponse(ticket = value, tier = if (value == null) PLAN_FREE else PLAN_PRO, expiresAt = expiresAt)

    private fun provider(isLite: Boolean = false) = RankTicketProvider(
        entitlement = { snapshot },
        loggedInUid = { uid },
        isLite = isLite,
        fetchTicket = { respond(fetches.incrementAndGet()) },
        clock = { now },
    )

    @Test
    fun `no network when logged out, lite, or locally free`() {
        val p = provider()
        uid = 0L
        assertNull(p.currentTicket())
        uid = 9527L
        snapshot = EntitlementSnapshot(MembershipTier.FREE, rankGateEnabled = true)
        assertNull(p.currentTicket())
        assertNull(p.renewAfterRejection(null))
        snapshot = EntitlementSnapshot(MembershipTier.MAX, rankGateEnabled = true)
        assertNull(provider(isLite = true).currentTicket())
        assertEquals(0, fetches.get())
    }

    @Test
    fun `gate disabled by server still fetches because server signs max for such uids`() {
        snapshot = EntitlementSnapshot(MembershipTier.FREE, rankGateEnabled = false)
        assertEquals("t1", provider().currentTicket())
    }

    @Test
    fun `caches until five minutes before expiry then refreshes`() {
        val p = provider()
        assertEquals("t1", p.currentTicket())
        now += 24 * 60_000L
        assertEquals("t1", p.currentTicket())
        assertEquals(1, fetches.get())
        now += 2 * 60_000L // 距过期 4 分钟
        assertEquals("t2", p.currentTicket())
        assertEquals(2, fetches.get())
    }

    @Test
    fun `account switch and tier change force a new ticket`() {
        val p = provider()
        assertEquals("t1", p.currentTicket())
        uid = 1L
        assertEquals("t2", p.currentTicket())
        snapshot = EntitlementSnapshot(MembershipTier.MAX, rankGateEnabled = true)
        assertEquals("t3", p.currentTicket())
        assertEquals("t3", p.currentTicket())
        assertEquals(3, fetches.get())
    }

    @Test
    fun `failure keeps an unexpired ticket and backs off`() {
        val p = provider()
        assertEquals("t1", p.currentTicket())
        respond = { throw IOException("offline") }
        now += 26 * 60_000L // 进入刷新窗口
        assertEquals("t1", p.currentTicket())
        assertEquals("t1", p.currentTicket())
        assertEquals(2, fetches.get()) // 退避期内不再打签发接口
        now += 5 * 60_000L // 旧票过期
        assertNull(p.currentTicket())
    }

    @Test
    fun `failure without a previous ticket yields null and never throws`() {
        respond = { throw IllegalStateException("boom") }
        val p = provider()
        assertNull(p.currentTicket())
        assertNull(p.currentTicket())
        assertEquals(1, fetches.get())
        now += RankTicketProvider.FAILURE_RETRY_MS
        assertNull(p.currentTicket())
        assertEquals(2, fetches.get())
    }

    @Test
    fun `server says free means no header and a delayed re-check`() {
        respond = { ticket(null, null) }
        val p = provider()
        assertNull(p.currentTicket())
        assertNull(p.currentTicket())
        assertEquals(1, fetches.get())
        now += RankTicketProvider.NO_TICKET_RETRY_MS
        assertNull(p.currentTicket())
        assertEquals(2, fetches.get())
    }

    @Test
    fun `short lived ticket is not refetched on every request`() {
        respond = { n -> ticket("t$n", now + 2 * 60_000L) }
        val p = provider()
        assertEquals("t1", p.currentTicket())
        now += 30_000L
        assertEquals("t1", p.currentTicket())
        assertEquals(1, fetches.get())
    }

    @Test
    fun `renew after rejection fetches once and dedupes concurrent rejections`() {
        val p = provider()
        assertEquals("t1", p.currentTicket())
        now += 60_000L
        assertEquals("t2", p.renewAfterRejection("t1"))
        // 另一个带着 t1 的请求同时被拒：直接拿已换好的 t2
        assertEquals("t2", p.renewAfterRejection("t1"))
        assertEquals(2, fetches.get())
        // 刚换的 t2 立刻又被拒：不再打签发接口
        assertNull(p.renewAfterRejection("t2"))
        assertEquals(2, fetches.get())
    }

    @Test
    fun `renew returning the same rejected ticket means no retry`() {
        respond = { ticket("same", now + 30 * 60_000L) }
        val p = provider()
        assertEquals("same", p.currentTicket())
        now += 60_000L
        assertNull(p.renewAfterRejection("same"))
    }

    @Test
    fun `failed renew drops the rejected ticket`() {
        val p = provider()
        assertEquals("t1", p.currentTicket())
        now += 60_000L
        respond = { throw IOException("offline") }
        assertNull(p.renewAfterRejection("t1"))
        assertNull(p.currentTicket())
    }

    @Test
    fun `invalidate forces a refetch`() {
        val p = provider()
        assertEquals("t1", p.currentTicket())
        p.invalidate()
        assertEquals("t2", p.currentTicket())
    }

    @Test
    fun `concurrent callers share a single fetch`() {
        val release = CountDownLatch(1)
        respond = { n ->
            release.await(5, TimeUnit.SECONDS)
            ticket("t$n", now + 30 * 60_000L)
        }
        val p = provider()
        val pool = Executors.newFixedThreadPool(8)
        try {
            val results = (1..8).map { pool.submit<String?> { p.currentTicket() } }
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
