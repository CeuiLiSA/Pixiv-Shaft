package ceui.pixiv.db.discovery

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.SystemClock
import android.util.Log
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ceui.lisa.database.AppDatabase
import ceui.lisa.database.DownloadEntity
import ceui.loxia.ImageUrls
import ceui.loxia.Tag
import ceui.loxia.User
import ceui.pixiv.api.model.Illust
import ceui.pixiv.db.DiscoveryEntity
import ceui.pixiv.download.DownloadMetadata
import ceui.pixiv.download.model.DownloadRecordSlim
import ceui.pixiv.workmeta.WorkMetadataKey
import ceui.pixiv.workmeta.WorkMetadataStore
import com.google.gson.Gson
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DiscoveryMetadataDeviceTest {
    private val gson = Gson()

    @Test fun loadsFirstPageAfterBackfillAndWhileWritingDownloadCompletions() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val target = instrumentation.targetContext
        // Keep the instrumented process visible on devices that freeze background apps.
        val activity = ceui.lisa.activities.MainActivity::class.java.name
        val launch = "am start -W -n ${target.packageName}/$activity"
        android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(launch))
            .bufferedReader().use { assertTrue(it.readText().contains("Status: ok")) }
        val scratch = File(target.cacheDir, "discovery-device-${SystemClock.elapsedRealtimeNanos()}").apply { mkdirs() }
        val context = object : ContextWrapper(target) {
            override fun getDatabasePath(name: String): File = File(scratch, File(name).name)

            // Older SQLiteOpenHelper versions open by name through ContextWrapper.
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?) =
                target.openOrCreateDatabase(getDatabasePath(name).absolutePath, mode, factory)

            override fun openOrCreateDatabase(
                name: String,
                mode: Int,
                factory: SQLiteDatabase.CursorFactory?,
                errorHandler: DatabaseErrorHandler?,
            ) = target.openOrCreateDatabase(getDatabasePath(name).absolutePath, mode, factory, errorHandler)
        }
        val db = Room.databaseBuilder(target, AppDatabase::class.java, File(scratch, "room-test.db").absolutePath)
            .setJournalMode(androidx.room.RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .build()
        val executor = Executors.newFixedThreadPool(9)
        try {
            val store = WorkMetadataStore(context)
            // Check isolation before the first backfill can write any sample data.
            store.read(WorkMetadataKey(WorkMetadataKey.Kind.ILLUST, 1))
            assertTrue(File(scratch, WorkMetadataStore.DATABASE_NAME).isFile)
            val metadata = DiscoveryMetadata(db, store, gson)
            val dao = db.discoveryDao()
            val original = (1L..2000L).map { candidate(it) }
            dao.insertAll(original)
            val pageSize = 30
            val before = SystemClock.elapsedRealtimeNanos()
            val legacy = dao.getUnshown(pageSize * 4).take(pageSize).map {
                gson.fromJson(it.illustJson, Illust::class.java)
            }
            val legacyMs = elapsedMs(before)
            assertEquals(pageSize, legacy.size)

            var after = 0L
            while (true) after = metadata.adoptPage(after) {} ?: break
            assertEquals(2000, dao.count())
            val reader = DiscoveryPool(db, ProfileManager(target), DiscoveryMetadata(db, WorkMetadataStore(context), gson))
            val start = SystemClock.elapsedRealtimeNanos()
            val initial = reader.getDiscoveryFeedDiversified(pageSize)
            val firstPageMs = elapsedMs(start)
            assertEquals(pageSize, initial.size)
            assertTrue(initial.all { it.row.metadataRevision != null && it.illust.image_urls?.medium != null })
            assertEquals(2000, dao.countUnshown())
            Log.i(TAG, "First page legacy SQL plus parse=${legacyMs}ms, cold repository=${firstPageMs}ms, cards=${initial.size}")

            val downloads = DownloadMetadata(store, db.downloadDao())
            val workerCount = 8
            val perWorker = 24
            fun measureDownloads(startId: Long, concurrent: Boolean): List<Double> {
                val ready = CountDownLatch(workerCount + if (concurrent) 1 else 0)
                val begin = CountDownLatch(1)
                val downloadStarted = CountDownLatch(1)
                val durations = ConcurrentLinkedQueue<Double>()
                val publish = if (concurrent) {
                    executor.submit {
                        ready.countDown()
                        assertTrue(begin.await(10, TimeUnit.SECONDS))
                        assertTrue(downloadStarted.await(10, TimeUnit.SECONDS))
                        (3000L until 3720L).chunked(24).forEach { ids ->
                            metadata.publish(ids.map { candidate(it, score = 10000f + it) }, keep = 2000)
                        }
                    }
                } else {
                    null
                }
                val completions = (0 until workerCount).map { worker ->
                    executor.submit {
                        ready.countDown()
                        assertTrue(begin.await(10, TimeUnit.SECONDS))
                        repeat(perWorker) { index ->
                            // Workers complete different files for the same works, exercising revision deduplication.
                            val id = startId + index
                            val record = download(id, worker)
                            downloadStarted.countDown()
                            val t = SystemClock.elapsedRealtimeNanos()
                            assertTrue(downloads.insert(record))
                            durations.add(elapsedMs(t))
                        }
                    }
                }
                assertTrue(ready.await(10, TimeUnit.SECONDS))
                begin.countDown()
                if (concurrent) {
                    val page = DiscoveryPool(db, ProfileManager(target), metadata).getDiscoveryFeedDiversified(pageSize)
                    assertEquals(pageSize, page.size)
                }
                completions.forEach { it.get(30, TimeUnit.SECONDS) }
                publish?.get(30, TimeUnit.SECONDS)
                assertEquals(workerCount * perWorker, durations.size)
                return durations.sorted()
            }

            val baseline = measureDownloads(4000L, concurrent = false)
            val concurrent = measureDownloads(5000L, concurrent = true)
            Log.i(
                TAG,
                "Download writes=${concurrent.size}, baseline p95=${p95(baseline)}ms, " +
                    "concurrent p95=${p95(concurrent)}ms, discovery writes=720"
            )
            for (id in 5000L until (5000L + perWorker)) {
                val revisions = (0 until workerCount).map { worker ->
                    val row = db.downloadDao().getDownloadByFileName(fileName(id, worker))
                    assertNotNull(row)
                    assertNotNull(row.metadataRevision)
                    assertFalse(downloads.read(row).isNullOrBlank())
                    row.metadataRevision
                }
                assertEquals(1, revisions.toSet().size)
            }
            metadata.reconcilePins {}
            assertEquals(2000, dao.count())
            assertEquals(2000, store.pins("discovery:pool", null, 2001).size)
        } finally {
            executor.shutdownNow()
            db.close()
            scratch.deleteRecursively()
        }
    }

    private fun candidate(id: Long, score: Float = id.toFloat()): DiscoveryEntity {
        val illust = art(id)
        return DiscoveryEntity(id, gson.toJson(illust), score, "device", authorId = id)
    }

    private fun art(id: Long) = Illust(
        id = id, title = "Illustration $id", type = "illust", visible = true, page_count = 1,
        image_urls = ImageUrls(medium = "https://example.test/$id.jpg"),
        tags = List(10) { Tag(name = "illustration-$it") }, user = User(id = id, name = "Author $id"),
        caption = "Work caption for $id. ".repeat(70),
    )

    private fun download(id: Long, worker: Int) = DownloadEntity().apply {
        fileName = fileName(id, worker)
        filePath = "/test/$fileName"
        illustId = id
        downloadTime = 100
        illustGson = gson.toJson(DownloadRecordSlim.toSlim(art(id)))
    }

    private fun fileName(id: Long, worker: Int) = "$id-$worker.jpg"
    private fun elapsedMs(start: Long) = (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000.0
    private fun p95(sorted: List<Double>) = sorted[(sorted.size * 95 + 99) / 100 - 1]

    private companion object {
        const val TAG = "DiscoveryDeviceTest"
    }
}
