package ceui.pixiv.ui.settings

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MoonRevisionTest {
    @Test
    fun ignoresAnOlderReplicaWhenUpgrading() {
        val local = MoonRevision(version = 7, updatedAt = 0)
        assertFalse(MoonRevision(version = 6, updatedAt = 90).isNewerThan(local))
        assertFalse(MoonRevision(version = 7, updatedAt = 100).isNewerThan(local))
        assertTrue(MoonRevision(version = 8, updatedAt = 110).isNewerThan(local))
    }

    @Test
    fun comparesServerTimestampsOnceTheDeviceHasOne() {
        val local = MoonRevision(version = 7, updatedAt = 100)
        assertFalse(MoonRevision(version = 8, updatedAt = 90).isNewerThan(local))
        assertTrue(MoonRevision(version = 6, updatedAt = 110).isNewerThan(local))
        assertTrue(MoonRevision(version = 8, updatedAt = 100).isNewerThan(local))
        assertFalse(local.isNewerThan(local))
    }
}
