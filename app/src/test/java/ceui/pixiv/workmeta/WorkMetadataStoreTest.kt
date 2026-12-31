package ceui.pixiv.workmeta

import android.app.Application
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class WorkMetadataStoreTest {
    private lateinit var store: WorkMetadataStore
    private val key = WorkMetadataKey(WorkMetadataKey.Kind.ILLUST, 42)

    @Before fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase(WorkMetadataStore.DATABASE_NAME)
        store = WorkMetadataStore(app)
    }

    @Test fun concurrentSnapshotsDeduplicateBytesAndKeepAllPins() {
        val original = """{"id":42,"title":"旧标题"}"""
        val edited = """{"id":42,"title":"新标题"}"""
        val snapshots = concurrently(96) { index ->
            val json = if (index % 4 == 0) edited else original
            store.putSnapshot(key, json, "owner:$index").also {
                assertEquals(json, store.read(key, it.revision))
            }
        }
        val originalRevision = snapshots[1].revision
        val editedRevision = snapshots[0].revision
        assertNotEquals(originalRevision, editedRevision)

        val revisions = snapshots.groupBy { it.revision }
        assertEquals(setOf(originalRevision, editedRevision), revisions.keys)
        assertTrue(revisions.values.all { group -> group.count { it.addedBytes > 0 } == 1 })
        val pins = store.pins("owner:", null, 128).associate { it.consumer to it.reference.revision }
        assertEquals(snapshots.indices.associate { "owner:$it" to snapshots[it].revision }, pins)
    }

    @Test fun concurrentCurrentWritesKeepTheMostCompleteAndRecentVersion() {
        val count = 96
        concurrently(count) { index ->
            store.putCurrent(key, """{"id":42,"version":$index}""", index % 3, count - index.toLong(), "owner:$index")
        }

        assertEquals("""{"id":42,"version":2}""", store.read(key))
        assertEquals(count, store.pins("owner:", null, 128).size)
    }

    @Test fun warmedPinsAndValuesCanBeRemovedAndWrittenAgain() {
        val json = """{"id":42,"title":"Snapshot"}"""
        val original = store.putSnapshot(key, json, "owner:first")
        val reference = WorkMetadataStore.Reference(key, original.revision)
        val second = WorkMetadataStore.Pin(reference, "owner:second")
        assertEquals(0, store.putSnapshot(key, json, second.consumer).addedBytes)

        store.release(listOf(second))
        assertEquals(0, store.putSnapshot(key, json, second.consumer).addedBytes)
        assertTrue(second in store.pins("owner:", null, 8))

        store.removeConsumer("owner:first", key)
        store.removeConsumer(second.consumer)
        val afterCooldown = System.currentTimeMillis() + WorkMetadataStore.RETENTION_MS + 1_000
        assertEquals(1, store.reclaimCooled(afterCooldown).deleted)
        assertNull(store.read(key, reference.revision))

        val restored = store.putSnapshot(key, json, second.consumer)
        assertEquals(original.revision, restored.revision)
        assertEquals(original.addedBytes, restored.addedBytes)
        assertEquals(listOf(second), store.pins("owner:", null, 8))
        assertEquals(json, store.read(key, restored.revision))
    }

    @Test fun pinCursorSeeksAcrossRevisionsWorksKindsAndConsumers() {
        val anotherWork = key.copy(id = 51)
        val novel = key.copy(kind = WorkMetadataKey.Kind.NOVEL)
        store.putSnapshot(key, "first", "history:a")
        store.putSnapshot(key, "second", "history:a")
        store.putSnapshot(anotherWork, "third", "history:a")
        store.putSnapshot(novel, "fourth", "history:a")
        store.putSnapshot(key, "fifth", "history:b")
        store.putSnapshot(key, "excluded", "other")

        val expected = store.pins("history:", null, 10)
        assertEquals(5, expected.size)
        var after: WorkMetadataStore.Pin? = null
        val paged = buildList {
            while (true) {
                val next = store.pins("history:", after, 1).singleOrNull() ?: break
                check(size < expected.size)
                add(next)
                after = next
            }
        }
        assertEquals(expected, paged)
    }

    @Test fun reclamationResumesAfterBothBatchLimitsAndCanDeleteAnOversizedValue() {
        repeat(4) { index ->
            store.putSnapshot(key, "snapshot $index", "owner")
        }
        store.removeConsumer("owner")
        val cooledAt = System.currentTimeMillis() + WorkMetadataStore.RETENTION_MS + 1_000

        assertEquals(WorkMetadataStore.ReclaimBatch(0, false), store.reclaimCooled())
        assertEquals(WorkMetadataStore.ReclaimBatch(1, true), store.reclaimCooled(cooledAt, payloadLimit = 1))
        assertEquals(WorkMetadataStore.ReclaimBatch(2, true), store.reclaimCooled(cooledAt, limit = 2))
        assertEquals(WorkMetadataStore.ReclaimBatch(1, false), store.reclaimCooled(cooledAt))
        assertEquals(WorkMetadataStore.ReclaimBatch(0, false), store.reclaimCooled(cooledAt))
    }

    private fun <T> concurrently(count: Int, action: (Int) -> T): List<T> {
        val ready = CountDownLatch(12)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(12)
        try {
            val futures = (0 until count).map { index ->
                executor.submit(Callable {
                    ready.countDown()
                    check(start.await(10, SECONDS))
                    action(index)
                })
            }
            assertTrue(ready.await(10, SECONDS))
            start.countDown()
            return futures.map { it.get(20, SECONDS) }
        } finally {
            start.countDown()
            executor.shutdownNow()
        }
    }
}
