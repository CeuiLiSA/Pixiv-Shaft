package ceui.pixiv.download

import ceui.lisa.utils.Settings
import ceui.pixiv.ui.usage.MembershipTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadConcurrencyPolicyTest {

    @Test
    fun `options expose only 1 2 3 8 16 on standard builds and 1 2 3 on lite builds`() {
        assertEquals(
            listOf(1, 2, 3, 8, 16),
            DownloadConcurrencyPolicy.options(isLite = false).map { it.count },
        )
        assertEquals(
            listOf(
                MembershipTier.FREE,
                MembershipTier.FREE,
                MembershipTier.FREE,
                MembershipTier.PRO,
                MembershipTier.MAX,
            ),
            DownloadConcurrencyPolicy.options(isLite = false).map { it.requiredTier },
        )
        assertEquals(
            listOf(1, 2, 3),
            DownloadConcurrencyPolicy.options(isLite = true).map { it.count },
        )
        assertEquals(DownloadConcurrencyPolicy.MAX_CONCURRENT_DOWNLOADS, Settings.MAX_CONCURRENT_DOWNLOADS)
    }

    @Test
    fun `unlock matrix enforces Free 1-3, PRO up to 8, MAX up to 16, and Lite up to 3`() {
        val options = DownloadConcurrencyPolicy.ALL_OPTIONS.associateBy { it.count }

        // FREE
        assertTrue(DownloadConcurrencyPolicy.isUnlocked(options.getValue(1), MembershipTier.FREE, isLite = false))
        assertTrue(DownloadConcurrencyPolicy.isUnlocked(options.getValue(2), MembershipTier.FREE, isLite = false))
        assertTrue(DownloadConcurrencyPolicy.isUnlocked(options.getValue(3), MembershipTier.FREE, isLite = false))
        assertFalse(DownloadConcurrencyPolicy.isUnlocked(options.getValue(8), MembershipTier.FREE, isLite = false))
        assertFalse(DownloadConcurrencyPolicy.isUnlocked(options.getValue(16), MembershipTier.FREE, isLite = false))

        // PRO
        assertTrue(DownloadConcurrencyPolicy.isUnlocked(options.getValue(3), MembershipTier.PRO, isLite = false))
        assertTrue(DownloadConcurrencyPolicy.isUnlocked(options.getValue(8), MembershipTier.PRO, isLite = false))
        assertFalse(DownloadConcurrencyPolicy.isUnlocked(options.getValue(16), MembershipTier.PRO, isLite = false))

        // MAX
        assertTrue(DownloadConcurrencyPolicy.isUnlocked(options.getValue(8), MembershipTier.MAX, isLite = false))
        assertTrue(DownloadConcurrencyPolicy.isUnlocked(options.getValue(16), MembershipTier.MAX, isLite = false))

        // Lite
        assertTrue(DownloadConcurrencyPolicy.isUnlocked(options.getValue(3), MembershipTier.MAX, isLite = true))
        assertFalse(DownloadConcurrencyPolicy.isUnlocked(options.getValue(8), MembershipTier.MAX, isLite = true))
        assertFalse(DownloadConcurrencyPolicy.isUnlocked(options.getValue(16), MembershipTier.MAX, isLite = true))
    }

    @Test
    fun `effectiveConcurrency snaps legacy values and caps by active membership tier`() {
        // FREE caps at 3
        assertEquals(1, DownloadConcurrencyPolicy.effectiveConcurrency(-1, MembershipTier.FREE, isLite = false))
        assertEquals(1, DownloadConcurrencyPolicy.effectiveConcurrency(0, MembershipTier.FREE, isLite = false))
        assertEquals(1, DownloadConcurrencyPolicy.effectiveConcurrency(1, MembershipTier.FREE, isLite = false))
        assertEquals(2, DownloadConcurrencyPolicy.effectiveConcurrency(2, MembershipTier.FREE, isLite = false))
        assertEquals(3, DownloadConcurrencyPolicy.effectiveConcurrency(3, MembershipTier.FREE, isLite = false))
        assertEquals(3, DownloadConcurrencyPolicy.effectiveConcurrency(4, MembershipTier.FREE, isLite = false))
        assertEquals(3, DownloadConcurrencyPolicy.effectiveConcurrency(5, MembershipTier.FREE, isLite = false))
        assertEquals(3, DownloadConcurrencyPolicy.effectiveConcurrency(8, MembershipTier.FREE, isLite = false))
        assertEquals(3, DownloadConcurrencyPolicy.effectiveConcurrency(16, MembershipTier.FREE, isLite = false))
        assertEquals(3, DownloadConcurrencyPolicy.effectiveConcurrency(32, MembershipTier.FREE, isLite = false))

        // PRO allows 1 / 2 / 3 / 8; removed intermediate values snap downward
        assertEquals(3, DownloadConcurrencyPolicy.effectiveConcurrency(4, MembershipTier.PRO, isLite = false))
        assertEquals(3, DownloadConcurrencyPolicy.effectiveConcurrency(5, MembershipTier.PRO, isLite = false))
        assertEquals(8, DownloadConcurrencyPolicy.effectiveConcurrency(8, MembershipTier.PRO, isLite = false))
        assertEquals(8, DownloadConcurrencyPolicy.effectiveConcurrency(12, MembershipTier.PRO, isLite = false))
        assertEquals(8, DownloadConcurrencyPolicy.effectiveConcurrency(16, MembershipTier.PRO, isLite = false))
        assertEquals(8, DownloadConcurrencyPolicy.effectiveConcurrency(32, MembershipTier.PRO, isLite = false))

        // MAX allows 1 / 2 / 3 / 8 / 16; removed intermediate values snap downward
        assertEquals(3, DownloadConcurrencyPolicy.effectiveConcurrency(5, MembershipTier.MAX, isLite = false))
        assertEquals(8, DownloadConcurrencyPolicy.effectiveConcurrency(8, MembershipTier.MAX, isLite = false))
        assertEquals(8, DownloadConcurrencyPolicy.effectiveConcurrency(12, MembershipTier.MAX, isLite = false))
        assertEquals(16, DownloadConcurrencyPolicy.effectiveConcurrency(16, MembershipTier.MAX, isLite = false))
        assertEquals(16, DownloadConcurrencyPolicy.effectiveConcurrency(20, MembershipTier.MAX, isLite = false))
        assertEquals(16, DownloadConcurrencyPolicy.effectiveConcurrency(32, MembershipTier.MAX, isLite = false))

        // Lite always caps at 3
        assertEquals(3, DownloadConcurrencyPolicy.effectiveConcurrency(16, MembershipTier.MAX, isLite = true))
    }

    @Test
    fun `maxAllowedFor matches tier boundaries`() {
        assertEquals(3, DownloadConcurrencyPolicy.maxAllowedFor(MembershipTier.FREE, isLite = false))
        assertEquals(8, DownloadConcurrencyPolicy.maxAllowedFor(MembershipTier.PRO, isLite = false))
        assertEquals(16, DownloadConcurrencyPolicy.maxAllowedFor(MembershipTier.MAX, isLite = false))
        assertEquals(3, DownloadConcurrencyPolicy.maxAllowedFor(MembershipTier.MAX, isLite = true))
    }
}
