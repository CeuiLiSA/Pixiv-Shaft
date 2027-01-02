package ceui.pixiv.db.discovery

import android.app.Application
import android.content.Context
import androidx.room.Room
import ceui.lisa.activities.Shaft
import ceui.lisa.database.AppDatabase
import ceui.lisa.database.DownloadEntity
import ceui.lisa.utils.Params
import ceui.loxia.ImageUrls
import ceui.loxia.Tag
import ceui.loxia.User
import ceui.pixiv.api.model.Illust
import ceui.pixiv.db.DiscoveryEntity
import ceui.pixiv.db.HistoryRecord
import ceui.pixiv.db.LocalHistoryMetadata
import ceui.pixiv.download.DownloadMetadata
import ceui.pixiv.workmeta.EngagementObservation
import ceui.pixiv.workmeta.WorkEngagement
import ceui.pixiv.workmeta.WorkMetadataKey
import ceui.pixiv.workmeta.WorkMetadataStore
import com.google.gson.Gson
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

internal fun discoveryPoolForTest(app: Context): DiscoveryPool {
    val db = AppDatabase.getAppDatabase(app)
    return DiscoveryPool(db, ProfileManager(app), DiscoveryMetadata(db, WorkMetadataStore(app), Gson()))
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class DiscoveryMetadataTest {
    private lateinit var db: AppDatabase
    private lateinit var store: WorkMetadataStore
    private lateinit var metadata: DiscoveryMetadata
    private val dao get() = db.discoveryDao()
    private val gson = Gson()

    @Before fun open() {
        val app = RuntimeEnvironment.getApplication()
        Shaft.sGson = gson
        app.deleteDatabase(WorkMetadataStore.DATABASE_NAME)
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        store = WorkMetadataStore(app)
        metadata = DiscoveryMetadata(db, store, gson)
    }

    @After fun close() {
        db.close()
    }

    @Test fun downloadProfilePreservesPageWeightNewestUsableVersionAndLegacyEntries() {
        val downloads = DownloadMetadata(store, db.downloadDao())
        fun entry(name: String, id: Long, json: String, time: Long) = DownloadEntity().apply {
            fileName = name
            filePath = "/$name"
            illustId = id
            illustGson = json
            downloadTime = time
        }
        assertTrue(downloads.insert(entry("cached.jpg", 42, gson.toJson(art(42)), 900)))
        val cached = db.downloadDao().getDownloadByFileName("cached.jpg")
        assertNotNull(cached.metadataRevision)
        val entries = buildList {
            add(entry("broken.jpg", 42, "{broken", 901))
            add(cached)
            repeat(101) { index ->
                add(entry("page$index.jpg", 42, gson.toJson(art(42).copy(title = "older")), 800L - index))
            }
            add(entry("legacy.jpg", 0, gson.toJson(art(43)), 600))
            add(entry("earlier.jpg", 43, gson.toJson(art(43)), 500))
            add(entry("book" + Params.NOVEL_KEY, 44, gson.toJson(art(44)), 400))
        }
        val works = collectProfileDownloads(entries, downloads, gson)
        assertEquals(setOf(42L, 43L), works.keys)
        assertEquals(510f, works.getValue(42).weight, 0f)
        assertEquals(900L, works.getValue(42).timestamp)
        assertEquals(art(42).title, works.getValue(42).illust.title)
        assertEquals(10f, works.getValue(43).weight, 0f)
        assertEquals(600L, works.getValue(43).timestamp)
    }

    @Test fun reusesPublicSnapshotAndHydratesLatestVerifiedCountsForScoring() {
        val original = art(42).copy(
            caption = "Full caption",
            is_bookmarked = true,
            user = User(id = 7, name = "Author", is_followed = true),
            total_view = 2000,
            total_bookmarks = 35
        )
        assertTrue(
            LocalHistoryMetadata(store).record(
                db,
                HistoryRecord(12, "illust", 42, 5, original.title.orEmpty(), gson.toJson(original)),
                null
            )
        )
        val revision = db.localHistoryDao().metadataRevision(12, "illust", 42)

        val observation = EngagementObservation(WorkEngagement(5000, 89), recordedAt = 6, fetchedAt = 6)
        assertTrue(
            store.retainSharedSnapshot(
                WorkMetadataStore.Reference(key(42), requireNotNull(revision)),
                "watch_later:illust",
                listOf(observation),
            )
        )
        val collected = original.copy(caption = null, is_bookmarked = false, total_view = 7, total_bookmarks = 2)
        metadata.publish(listOf(row(collected, time = 500)), keep = 2000)
        val attached = dao.rows(listOf(42)).single()
        assertEquals(revision, attached.metadataRevision)
        assertFalse(attached.illustJson.contains("Full caption"))
        val display = metadata.readSelected(listOf(42)).single().illust
        assertEquals("Full caption", display.caption)
        assertEquals(7, display.total_view)
        assertNull(display.is_bookmarked)
        assertNull(display.user?.is_followed)
        val scored = metadata.materialize(listOf(attached), forScoring = true).single().illust
        assertEquals(5000, scored.total_view)
        assertEquals(89, scored.total_bookmarks)

        val changed = collected.copy(tags = listOf(Tag(name = "different")))
        metadata.publish(listOf(row(changed, time = 501)), keep = 2000, fetchedAt = mapOf(42L to 501))
        val replaced = dao.rows(listOf(42)).single()
        assertNotEquals(revision, replaced.metadataRevision)
        assertEquals(changed.tags, metadata.readSelected(listOf(42)).single().illust.tags)
        assertEquals(7, metadata.materialize(listOf(replaced), forScoring = true).single().illust.total_view)
    }

    @Test fun adoptsLegacyRowsWithoutChangingRankingAndKeepsRestrictedOutOfSharing() {
        val old = row(art(31), score = 3.5f).copy(shown = true)
        val restricted = row(art(32).copy(visible = false, restrict = 1))
        dao.insertAll(listOf(old, restricted))
        assertEquals(listOf(32L), dao.unshownRanks(20).map { it.illustId })
        assertEquals(32L, metadata.adoptPage(0) {})
        assertNull(metadata.adoptPage(32) {})
        val adopted = dao.rows(listOf(31)).single()
        assertNotNull(adopted.metadataRevision)
        assertEquals(old.copy(illustJson = adopted.illustJson, metadataRevision = adopted.metadataRevision), adopted)
        val isolated = dao.rows(listOf(32)).single()
        assertNotNull(isolated.metadataRevision)
        assertTrue(store.sharedSnapshots(key(32)).isEmpty())
        val hydrated = metadata.readSelected(listOf(32, 31))
        assertEquals(listOf(32L, 31L), hydrated.map { it.illust.id })
        assertEquals(false, hydrated.first().illust.visible)
        assertEquals(1, hydrated.first().illust.restrict)
        assertEquals(listOf(32L), dao.unshownRanks(20).map { it.illustId })
    }

    @Test fun trimAndReconcileReleaseOnlyDiscoveryPins() {
        metadata.publish(listOf(row(art(51), score = 1f), row(art(52), score = 2f)), keep = 2)
        val evicted = dao.rows(listOf(51)).single()
        val shared = WorkMetadataStore.Reference(key(51), requireNotNull(evicted.metadataRevision))
        assertTrue(store.retainSharedSnapshot(shared, "watch_later:illust", emptyList()))
        val orphan = store.putSnapshot(key(99), gson.toJson(art(99)), setOf("discovery:pool"), 1)
        metadata.publish(listOf(row(art(53), score = 3f)), keep = 2)
        assertEquals(listOf(53L, 52L), dao.unshownRanks(20).map { it.illustId })
        assertTrue(store.pins("discovery:pool", null, 100).none { it.reference == shared })
        metadata.reconcilePins {}
        store.reclaimRetiredFor("discovery:pool")
        assertNotNull(store.read(shared.key, shared.revision))
        assertNull(store.read(key(99), orphan.revision))
    }

    @Test fun trimKeepsTheSameTopScoresAtATieAndDeletesInlineRowsAcrossBatches() {
        dao.insertAll((1L..110L).map { row(art(it), score = 0f) })
        metadata.publish(
            listOf(
                row(art(1001), score = 9f).copy(shown = true),
                row(art(1002), score = 9f),
                row(art(1003), score = 9f),
            ),
            keep = 2000
        )
        val expected = db.openHelper.readableDatabase.query(
            "SELECT illustId FROM discovery_table ORDER BY score DESC LIMIT 2",
        ).use { cursor ->
            buildSet { while (cursor.moveToNext()) add(cursor.getLong(0)) }
        }

        metadata.publish(listOf(row(art(1004), score = -1f)), keep = 2)

        assertEquals(2, dao.count())
        assertEquals(expected, dao.rows(listOf(1001, 1002, 1003)).map { it.illustId }.toSet())
        assertEquals(expected, store.pins("discovery:pool", null, 100).map { it.reference.key.id }.toSet())
    }

    @Test fun missingPayloadKeepsRenderableSummaryAndSkipsPartialRescore() {
        metadata.publish(listOf(row(art(40))), keep = 5)
        val attached = dao.rows(listOf(40)).single()
        val ref = WorkMetadataStore.Reference(key(40), requireNotNull(attached.metadataRevision))
        store.release(listOf(WorkMetadataStore.Pin(ref, "discovery:pool")))
        store.reclaimRetiredFor("discovery:pool")
        val card = metadata.readSelected(listOf(40)).single().illust
        assertEquals(art(40).title, card.title)
        assertEquals(art(40).image_urls, card.image_urls)
        assertEquals(art(40).tags, card.tags)
        assertTrue(metadata.materialize(listOf(attached), forScoring = true).isEmpty())
    }

    private fun key(id: Long) = WorkMetadataKey(WorkMetadataKey.Kind.ILLUST, id)

    private fun art(id: Long) = Illust(
        id = id,
        type = "illust",
        title = "Work $id",
        caption = "Full caption",
        visible = true,
        image_urls = ImageUrls(medium = "https://example.test/$id.jpg"),
        tags = listOf(Tag(name = "color")),
        user = User(id = 7, name = "Author"),
    )

    private fun row(illust: Illust, score: Float = 1f, time: Long = 5L) =
        DiscoveryEntity(illust.id, gson.toJson(illust), score, "test", time, authorId = 7)
}
