package ceui.lisa.database

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ceui.pixiv.db.HistoryCloudChange
import ceui.pixiv.db.HistoryCloudDetail
import ceui.pixiv.db.HistoryCloudSummary
import ceui.pixiv.db.HistoryOperation
import ceui.pixiv.db.HistoryOperationPreparation
import ceui.pixiv.db.HistoryRecord
import ceui.pixiv.db.HistoryTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HistoryCloudDaoTest {
    @Test
    fun windowsAndDetailsRespectAccountAndDeletionObservations() = withDatabase { db ->
        val cloud = db.cloudHistoryDao()
        val local = db.localHistoryDao()
        val types = listOf("illust")
        fun page(uid: Long) = local.accountPage(uid, types, null, null, null, null, 30)
        fun applyHead(uid: Long, generation: String, observed: Long, checked: Long, vararg items: HistoryCloudSummary) =
            cloud.applyWindow(uid, generation, "illust", types, null, null, null, observed, true, items.toList(), checked)

        assertTrue(cloud.applyChanges(42, "generation", null, "a7", 7, "base7", true, emptyList()))
        assertTrue(cloud.applyChanges(43, "generation", null, "b3", 3, "base3", true, emptyList()))
        val cloudOnly = HistoryCloudSummary("illust", 1, 400, "thumb", thumbUrl = "thumb.jpg", rowVersion = 7)
        val localCopy = HistoryCloudSummary("illust", 2, 300, "remote", rowVersion = 6)
        local.record(HistoryRecord(42, "illust", 2, 200, "local", """{"local":true}"""), null)
        assertTrue(applyHead(42, "generation", 7, 1, cloudOnly, localCopy))
        assertEquals(listOf(1L, 2L), page(42).map { it.targetId })
        val withoutCloud = local.accountPage(42, types, null, null, null, null, 30, includeCloud = false).single()
        assertEquals(2L, withoutCloud.targetId)
        assertEquals(200L, withoutCloud.viewedAt)
        assertEquals(300L, page(42).last().viewedAt)
        assertEquals("""{"local":true}""", page(42).last().payload)
        assertEquals("thumb.jpg", page(42).first().thumbnailUrl)
        assertEquals("", page(42).first().payload)
        assertTrue(page(43).isEmpty())
        assertEquals(listOf(HistoryTarget("illust", 1)), cloud.missingSnapshots(42, page(42).map { it.target }))
        val detail = HistoryCloudDetail("illust", 1, 400, 7, """{"remote":true}""")
        assertEquals(0, cloud.applyDetails(43, "generation", 7, listOf(detail)))
        assertEquals(1, cloud.applyDetails(42, "generation", 7, listOf(detail)))
        assertEquals("""{"remote":true}""", page(42).first().payload)
        assertTrue(cloud.missingSnapshots(42, page(42).map { it.target }).isEmpty())

        val newerCloud = cloudOnly.copy(viewedAt = 402, title = "updated", rowVersion = 8)
        assertTrue(applyHead(42, "generation", 8, 1, newerCloud, localCopy))
        assertEquals("updated", page(42).first().title)
        assertEquals("", page(42).first().payload)
        assertEquals(listOf(HistoryTarget("illust", 1)), cloud.missingSnapshots(42, page(42).map { it.target }))
        assertEquals(0, cloud.applyDetails(42, "generation", 8, listOf(detail)))
        val newerDetail = detail.copy(viewedAt = 402, rowVersion = 8)
        assertEquals(1, cloud.applyDetails(42, "generation", 8, listOf(newerDetail)))

        val visit = HistoryRecord(42, "illust", 3, 100, "saved", """{"saved":true}""")
        local.record(visit, HistoryOperation("visit", 42, "session", 10, "upsert", "illust", 3, 100, visit.payload))
        val prepared = cloud.prepareNextOperation(42, 0) as HistoryOperationPreparation.Ready
        assertTrue(cloud.finishOperation(42, "visit", prepared.operation.orderId, "generation", 8, "base8", true))
        assertTrue(
            cloud.applyChanges(
                42,
                "generation",
                "a7",
                "a9",
                9,
                "base9",
                false,
                listOf(
                    HistoryCloudChange(8, "upsert", "illust", 3),
                    HistoryCloudChange(9, "clear_all"),
                )
            )
        )
        assertEquals(listOf(2L), page(42).map { it.targetId })
        assertEquals(200L, page(42).single().viewedAt)
        assertFalse(cloud.isCloudVisible(42, "illust", 1, 7))
        assertTrue(cloud.isCloudVisible(42, "illust", 1, null))
        assertFalse(applyHead(42, "generation", 7, 2, cloudOnly, localCopy))
        assertEquals(0, cloud.applyDetails(42, "generation", 7, listOf(detail)))

        val freshCloud = cloudOnly.copy(viewedAt = 401, rowVersion = 10)
        assertTrue(applyHead(42, "generation", 10, 3, freshCloud))
        local.enqueue(HistoryOperation("clear", 42, "session", 20, "clear_cloud"))
        assertFalse(cloud.isCloudVisible(42, "illust", 1, null))
        assertTrue(applyHead(42, "generation", 10, 4, freshCloud))
        assertEquals(listOf(2L), page(42).map { it.targetId })
        assertEquals(0, cloud.applyDetails(42, "generation", 10, listOf(detail.copy(viewedAt = 401, rowVersion = 10))))
        assertTrue(page(43).isEmpty())
    }

    @Test
    fun queuedVisitsKeepTheirKnownBaselineAndRetryTheExactAttempt() = withDatabase { db ->
        val cloud = db.cloudHistoryDao()
        val local = db.localHistoryDao()
        fun visit(id: Long, time: Long) {
            val payload = """{"id":$id}"""
            local.record(
                HistoryRecord(42, "illust", id, time, "visit", payload),
                HistoryOperation("visit$id", 42, "session", time, "upsert", "illust", id, time, payload)
            )
        }
        visit(1, 100)
        assertTrue(cloud.applyChanges(42, "generation", null, "change7", 7, "base7", true, emptyList()))
        val unbound = cloud.prepareNextOperation(42, 0) as HistoryOperationPreparation.Expired
        assertEquals(1, cloud.discardOperation(42, unbound.operation.operationId, unbound.operation.orderId))

        visit(2, 110)
        assertTrue(
            cloud.applyChanges(
                42,
                "generation",
                "change7",
                "change8",
                8,
                "base8",
                false,
                listOf(HistoryCloudChange(8, "delete_one", "illust", 2))
            )
        )
        val ready = cloud.prepareNextOperation(42, 0) as HistoryOperationPreparation.Ready
        assertEquals("base7", ready.base)
        assertEquals(ready, cloud.prepareNextOperation(42, 0))
        assertTrue(cloud.finishOperation(42, "visit2", ready.operation.orderId, "generation", 8, "base8", false))

        local.enqueue(HistoryOperation("own-delete", 42, "session", 120, "delete_one", "illust", 3))
        visit(3, 130)
        val deletion = cloud.prepareNextOperation(42, 0) as HistoryOperationPreparation.Ready
        assertTrue(cloud.finishOperation(42, "own-delete", deletion.operation.orderId, "generation", 9, "base9", true))
        val afterOwnDelete = cloud.prepareNextOperation(42, 0) as HistoryOperationPreparation.Ready
        assertEquals("base9", afterOwnDelete.base)
        assertEquals(afterOwnDelete, cloud.prepareNextOperation(42, 0))
        local.enqueue(HistoryOperation("explicit", 42, "session", 140, "clear_cloud"))
        val explicit = cloud.prepareNextOperation(42, 0, allowVisits = false) as HistoryOperationPreparation.Ready
        assertEquals("explicit", explicit.operation.operationId)
        assertTrue(cloud.finishOperation(42, "visit3", afterOwnDelete.operation.orderId, "generation", 10, "base10", true))
        assertTrue(
            cloud.applyChanges(
                42,
                "generation",
                "change8",
                "change11",
                11,
                "base11",
                false,
                listOf(
                    HistoryCloudChange(9, "delete_one", "illust", 3),
                    HistoryCloudChange(10, "upsert", "illust", 3),
                    HistoryCloudChange(11, "clear_all"),
                )
            )
        )
        assertFalse(cloud.isCloudVisible(42, "illust", 3, 10))
        assertTrue(cloud.finishOperation(42, "explicit", explicit.operation.orderId, "generation", 11, "base11", true))
        val retained = local.accountPage(42, listOf("illust"), "3", null, null, null, 30).single()
        assertEquals(3L, retained.targetId)
        assertEquals(130L, retained.viewedAt)
    }

    private fun withDatabase(body: (AppDatabase) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            body(db)
        } finally {
            db.close()
        }
    }
}
