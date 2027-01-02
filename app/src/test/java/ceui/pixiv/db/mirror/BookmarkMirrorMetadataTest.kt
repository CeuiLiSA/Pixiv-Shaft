package ceui.pixiv.db.mirror

import android.app.Application
import androidx.room.Room
import ceui.lisa.activities.Shaft
import ceui.lisa.database.AppDatabase
import ceui.lisa.database.DownloadEntity
import ceui.loxia.ImageUrls
import ceui.loxia.Novel
import ceui.loxia.Tag
import ceui.loxia.User
import ceui.pixiv.api.model.Illust
import ceui.pixiv.api.model.UserPreview
import ceui.pixiv.db.EntityType
import ceui.pixiv.db.GeneralEntity
import ceui.pixiv.db.HistoryRecord
import ceui.pixiv.db.LocalHistoryMetadata
import ceui.pixiv.db.RecordType
import ceui.pixiv.db.WatchLaterRepository
import ceui.pixiv.download.DownloadMetadata
import ceui.pixiv.download.model.DownloadRecordSlim
import ceui.pixiv.workmeta.WorkMetadataKey
import ceui.pixiv.workmeta.WorkMetadataStore
import com.google.gson.Gson
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class BookmarkMirrorMetadataTest {
    private lateinit var db: AppDatabase
    private lateinit var store: WorkMetadataStore
    private lateinit var downloads: DownloadMetadata
    private lateinit var metadata: BookmarkMirrorMetadata
    private val dao get() = db.bookmarkMirrorDao()
    private val gson = Gson()
    private val shelf = BookmarkShelf(11, MirrorContentType.ILLUST, MirrorRestrict.PUBLIC)
    private val privateShelf = shelf.copy(restrict = MirrorRestrict.PRIVATE)
    private val novelShelf = shelf.copy(contentType = MirrorContentType.NOVEL)
    private val key = WorkMetadataKey(WorkMetadataKey.Kind.ILLUST, 42)
    private val art = Illust(
        id = 42, title = "Title", type = "manga", caption = "Complete description", visible = true,
        is_bookmarked = true, is_muted = false, total_bookmarks = 18, total_view = 911,
        user = User(id = 7, name = "Author", is_followed = false), page_count = 2,
        image_urls = ImageUrls(medium = "https://images.example/preview.png"),
        tags = listOf(Tag(name = "color")),
    )

    @Before fun open() {
        val app = RuntimeEnvironment.getApplication()
        Shaft.sGson = gson
        app.deleteDatabase(WorkMetadataStore.DATABASE_NAME)
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        store = WorkMetadataStore(app)
        downloads = DownloadMetadata(store, db.downloadDao())
        metadata = BookmarkMirrorMetadata(db, store, downloads, gson)
    }

    @After fun close() {
        db.close()
    }

    @Test fun fourConsumersCanHoldOneVersionWhileMirrorKeepsItsOwnObservedFields() {
        val history = LocalHistoryMetadata(store)
        val old = art.copy(
            total_view = 30,
            total_bookmarks = 5,
            is_bookmarked = false,
            is_muted = true,
            user = art.user?.copy(is_followed = true)
        )
        assertTrue(history.record(db, HistoryRecord(12, "manga", 42, 10, "Title", gson.toJson(old)), null))
        val revision = requireNotNull(db.localHistoryDao().metadataRevision(12, "manga", 42))
        val watchLater = WatchLaterRepository(db, store, downloads)
        watchLater.save(GeneralEntity(42, gson.toJson(art), EntityType.ILLUST, RecordType.WATCH_LATER, 11))
        val watch = requireNotNull(db.generalDao().getByRecordTypeAndId(RecordType.WATCH_LATER, 42))
        assertEquals(revision, watch.metadataRevision)

        val row = put()
        assertEquals(revision, row.metadataRevision)
        assertFalse(row.payloadJson.contains("Complete description"))
        val hydrated = requireNotNull(metadata.readIllusts(listOf(row)).single())
        assertEquals(art.caption, hydrated.caption)
        assertEquals(row.totalView, hydrated.total_view)
        assertEquals(row.totalBookmarks, hydrated.total_bookmarks)
        assertEquals(art.visible, hydrated.visible)
        assertEquals(art.is_bookmarked, hydrated.is_bookmarked)
        assertEquals(art.is_muted, hydrated.is_muted)
        assertEquals(art.user?.is_followed, hydrated.user?.is_followed)

        val download = DownloadEntity().apply {
            fileName = "42.png"
            filePath = "/42.png"
            illustId = 42
            downloadTime = 15
            illustGson = gson.toJson(DownloadRecordSlim.toSlim(art))
        }
        assertTrue(downloads.insert(download))
        assertEquals(revision, db.downloadDao().getDownloadByFileName("42.png").metadataRevision)
        downloads.clearAll()
        downloads.reclaimRetiredDownloads()
        assertNotNull(store.read(key, revision))
        assertEquals(art.caption, requireNotNull(metadata.readIllusts(listOf(row)).single()).caption)
    }

    @Test fun typedPageReadsPreserveViewerStateAndPositionsAcrossInlineMissingAndCorruptRows() {
        val history = LocalHistoryMetadata(store)
        val old = art.copy(total_view = 55, is_bookmarked = false, user = art.user?.copy(is_followed = true))
        assertTrue(history.record(db, HistoryRecord(11, "manga", 42, 10, "Title", gson.toJson(old)), null))
        val shared = put()
        val inline = BookmarkMirrorMapper.fromIllust(shelf, art.copy(id = 77), 1, 1, 20).row
        val rows = listOf(shared, inline.copy(payloadJson = "{broken"), inline, shared.copy(metadataRevision = "gone"))
        val actual = metadata.readIllusts(rows)
        assertEquals(art, actual.first())
        assertEquals(gson.fromJson(inline.payloadJson, Illust::class.java), actual[2])
        assertEquals(gson.fromJson(shared.payloadJson, Illust::class.java), actual[3])
        assertEquals(listOf(42L, null, 77L, 42L), actual.map { it?.id })
        assertEquals(art.is_bookmarked, actual.first()?.is_bookmarked)
        assertEquals(art.user?.is_followed, actual.first()?.user?.is_followed)
        assertEquals(art.total_view, actual.first()?.total_view)

        val novel = novelRow()
        metadata.writePage(listOf(novel.row), novel.tags)
        val attached = requireNotNull(dao.findRow(novelShelf.key, 42))
        val novels = metadata.readNovels(listOf(attached, novel.row))
        assertEquals("Novel description", novels.first()?.caption)
        assertEquals(novels.first(), novels.last())
    }

    @Test fun backfillPreservesOrderTagsAndLegacyPreviewThenUsesLightweightCover() {
        val legacy = BookmarkMirrorMapper.fromIllust(shelf, art, -3, 4, 20)
        dao.writePage(listOf(legacy.row.copy(previewUrl = null)), legacy.tags)
        val before = dao.findLatestPreviewForTag(shelf.key, "color")
        assertNull(before?.previewUrl)
        assertNotNull(before?.legacyPayloadJson)

        val novel = novelRow()
        dao.writePage(listOf(novel.row.copy(previewUrl = null)), novel.tags)
        val following = BookmarkMirrorMapper.fromUserPreview(
            shelf.copy(contentType = MirrorContentType.USER),
            UserPreview(user = User(id = 42)),
            0,
            1,
            20,
        )
        metadata.writePage(listOf(following.row), following.tags)
        assertNotNull(metadata.adoptPage(0) {})
        val row = requireNotNull(dao.findRow(shelf.key, 42))
        val novelStored = requireNotNull(dao.findRow(novelShelf.key, 42))
        assertNotNull(row.metadataRevision)
        assertNotNull(novelStored.metadataRevision)
        assertEquals(legacy.row.bookmarkSeq, row.bookmarkSeq)
        assertEquals(legacy.row.generation, row.generation)
        assertEquals(legacy.row.searchText, row.searchText)
        val tag = dao.findMirroredTagSummaries(shelf.key, 4).single()
        assertEquals(1, tag.hitCount)
        assertEquals(art.image_urls?.medium, tag.previewUrl)
        assertNull(tag.legacyPayloadJson)
        assertEquals(art.image_urls?.medium, dao.findLatestPreviewForTag(shelf.key, "color")?.previewUrl)
        assertEquals("manga", metadata.readIllusts(listOf(row)).single()?.type)
        assertEquals("Novel description", metadata.readNovels(listOf(novelStored)).single()?.caption)
        assertEquals(following.row.payloadJson, dao.findRow(following.row.shelfKey, 42)?.payloadJson)
    }

    @Test fun movingAndPruningReleaseOnlyTheRemovedShelfPins() {
        val old = put()
        val revision = requireNotNull(old.metadataRevision)
        val next = BookmarkMirrorMapper.fromIllust(privateShelf, art, 3, 2, 30)
        metadata.writePage(listOf(next.row), next.tags, replacing = listOf(shelf.key, privateShelf.key))
        assertNull(dao.findRow(shelf.key, 42))
        assertEquals(revision, dao.findRow(privateShelf.key, 42)?.metadataRevision)
        assertTrue(store.pins("bookmark_mirror:shared:${shelf.key}", null, 64).isEmpty())
        assertEquals(1, store.pins("bookmark_mirror:shared:${privateShelf.key}", null, 64).size)

        val another = shelf.copy(ownerUid = 12)
        val copy = BookmarkMirrorMapper.fromIllust(another, art, 1, 3, 40)
        metadata.writePage(listOf(copy.row), copy.tags)
        metadata.purgeOwner(privateShelf.ownerUid)
        store.reclaimCooled(afterCooldown())
        assertNotNull(store.read(key, revision))
        assertEquals(1, dao.deleteStaleRows(another.key, 4))
        metadata.reconcilePins {}
        store.reclaimCooled(afterCooldown())
        assertNull(store.read(key, revision))
    }

    @Test fun backfillChecksVisibilityForEachAccountEvenWhenWorkIdsMatch() {
        val history = LocalHistoryMetadata(store)
        assertTrue(history.record(db, HistoryRecord(11, "manga", 42, 10, "Title", gson.toJson(art)), null))
        val publicRevision = requireNotNull(db.localHistoryDao().metadataRevision(11, "manga", 42))
        val otherShelf = shelf.copy(ownerUid = 12)
        val visible = BookmarkMirrorMapper.fromIllust(shelf, art, 1, 1, 20)
        val hidden = BookmarkMirrorMapper.fromIllust(
            otherShelf,
            art.copy(visible = false, caption = null, image_urls = null),
            1,
            1,
            20,
        )
        dao.writePage(listOf(visible.row, hidden.row), visible.tags + hidden.tags)

        assertNotNull(metadata.adoptPage(0) {})
        assertEquals(publicRevision, dao.findRow(shelf.key, 42)?.metadataRevision)
        val scoped = requireNotNull(dao.findRow(otherShelf.key, 42))
        assertNotNull(scoped.metadataRevision)
        assertNotEquals(publicRevision, scoped.metadataRevision)
        val hydrated = requireNotNull(metadata.readIllusts(listOf(scoped)).single())
        assertEquals(false, hydrated.visible)
        assertNull(hydrated.caption)
        assertNull(hydrated.image_urls)
    }

    @Test fun unavailableMirrorRowOnlyHydratesItsOwnSnapshotAndMissingValuesUseCardFallback() {
        val visible = put()
        val unavailable = art.copy(visible = false, caption = null, image_urls = null)
        val other = BookmarkMirrorMapper.fromIllust(privateShelf, unavailable, 1, 1, 22)
        metadata.writePage(listOf(other.row), other.tags)
        val scoped = requireNotNull(dao.findRow(privateShelf.key, 42))
        assertNotEquals(visible.metadataRevision, scoped.metadataRevision)
        assertEquals(1, store.sharedSnapshots(key).size)
        assertEquals(visible.metadataRevision, store.sharedSnapshots(key).single().revision)
        val hydrated = requireNotNull(metadata.readIllusts(listOf(scoped)).single())
        assertEquals(false, hydrated.visible)
        assertNull(hydrated.caption)
        assertNull(hydrated.image_urls)

        store.removeConsumer("bookmark_mirror:shared:${shelf.key}", key)
        store.reclaimCooled(afterCooldown())
        val fallback = requireNotNull(metadata.readIllusts(listOf(visible)).single())
        assertEquals(art.id, fallback.id)
        assertEquals(art.title, fallback.title)
        assertEquals(art.image_urls?.medium, fallback.image_urls?.medium)
    }

    @Test fun fullPagesAndRepeatedRefreshesKeepOnePinPerRowAndStablePaging() {
        val all = (1L..97L).map { id ->
            BookmarkMirrorMapper.fromIllust(shelf, art.copy(id = id, title = "Work $id"), -id, 1, 10)
        }
        all.chunked(30).forEach { page -> metadata.writePage(page.map { it.row }, page.flatMap { it.tags }, fetched = true) }
        all.chunked(30).forEach { page -> metadata.writePage(page.map { it.row }, page.flatMap { it.tags }, fetched = true) }
        val ids = mutableListOf<Long>()
        var after = Long.MAX_VALUE
        while (true) {
            val rows = dao.rowsAfter(shelf.key, after, 30)
            if (rows.isEmpty()) break
            after = rows.last().bookmarkSeq
            assertTrue(rows.all { it.metadataRevision != null })
            ids += metadata.readIllusts(rows).map { work ->
                assertEquals("Complete description", work?.caption)
                requireNotNull(work).id
            }
        }
        assertEquals((1L..97L).toList(), ids)
        assertEquals(97, store.pins("bookmark_mirror:shared:${shelf.key}", null, 110).size)
    }

    @Test fun pageBatchesAndDownloadCompletionsCanPublishConcurrently() {
        val executor = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        try {
            val pages = executor.submit {
                start.await()
                (1L..120L).chunked(30).forEach { ids ->
                    val page = ids.map { id ->
                        BookmarkMirrorMapper.fromIllust(shelf, art.copy(id = id), -id, 1, 10)
                    }
                    metadata.writePage(page.map { it.row }, page.flatMap { it.tags }, fetched = true)
                }
            }
            val downloadsWritten = executor.submit {
                start.await()
                for (id in 31L..80L) {
                    val download = DownloadEntity().apply {
                        fileName = "$id.png"
                        filePath = "/$id.png"
                        illustId = id
                        downloadTime = 15
                        illustGson = gson.toJson(DownloadRecordSlim.toSlim(art.copy(id = id)))
                    }
                    assertTrue(downloads.insert(download))
                }
            }
            start.countDown()
            pages.get(20, TimeUnit.SECONDS)
            downloadsWritten.get(20, TimeUnit.SECONDS)
            assertEquals(120, dao.countOf(shelf.key))
            for (id in 31L..80L) {
                val download = requireNotNull(db.downloadDao().getDownloadByFileName("$id.png"))
                assertNotNull(download.metadataRevision)
                assertNotNull(downloads.read(download))
                assertNotNull(dao.findRow(shelf.key, id)?.metadataRevision)
            }
        } finally {
            executor.shutdownNow()
        }
    }

    private fun put(): BookmarkMirrorEntity {
        val built = BookmarkMirrorMapper.fromIllust(shelf, art, 0, 1, 20)
        metadata.writePage(listOf(built.row), built.tags)
        return requireNotNull(dao.findRow(shelf.key, 42))
    }

    private fun novelRow() = BookmarkMirrorMapper.fromNovel(
        novelShelf,
        Novel(id = 42, title = "Novel", visible = true, caption = "Novel description"),
        0,
        2,
        20,
    )

    private fun afterCooldown() = System.currentTimeMillis() + WorkMetadataStore.RETENTION_MS + 1_000
}
