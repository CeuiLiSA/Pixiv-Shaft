package ceui.pixiv.download

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import android.util.Log
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ceui.lisa.database.AppDatabase
import ceui.lisa.database.DownloadEntity
import ceui.lisa.utils.Params
import ceui.pixiv.workmeta.WorkMetadataStore
import com.google.gson.JsonParser
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Device-only verification, with independent databases and a replay of local download samples. */
@RunWith(AndroidJUnit4::class)
class DownloadValueDeviceReplayTest {
    private data class PageTiming(
        val totalUs: Long,
        val mainSqlUs: Long,
        val valueSqlUs: Long,
        val zstdUs: Long,
        val valueQueries: Long,
        val utf8Us: Long,
    )

    private data class Result(
        val mode: String,
        val reads: Int,
        val medianUs: Long,
        val p95Us: Long,
        val walBytes: Long,
        val frameCount: Long,
        val writeMs: Long,
        val stages: JSONObject,
    )

    @Test fun replay() {
        assumeTrue(
            "Explicitly opt in on a device with download fixtures",
            InstrumentationRegistry.getArguments().getString("downloadValueReplay") == "true",
        )
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext
        app.startActivity(
            Intent(Intent.ACTION_MAIN)
                .setClassName(app, "ceui.lisa.activities.MainActivity")
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        val live = AppDatabase.getAppDatabase(app)
        val liveDao = live.downloadDao()
        val liveMetadata = DownloadMetadata.from(app)
        val seeds = liveDao.getAll(900, 0)
            .filter { it.illustId > 0 && !it.fileName.contains(Params.NOVEL_KEY) }
            .mapNotNull { row -> liveMetadata.read(row)?.let { raw -> copy(row, raw) } }
        val sources = seeds.distinctBy { it.illustId }.take(80)
        check(seeds.size >= 300 && sources.size == 80) { "Insufficient fixtures: ${seeds.size} rows, ${sources.size} works" }
        Log.i(TAG, "paired replay ready: ${seeds.size} rows")
        val tasks = sources.flatMapIndexed { index, source ->
            val id = 850_000_000L + index
            val json = JsonParser.parseString(source.illustGson).asJsonObject.apply {
                addProperty("id", id)
            }.toString()
            (0..2).map { page ->
                DownloadEntity().apply {
                    fileName = "replay_${id}_p$page.jpg"
                    filePath = "file:///replay/${id}_p$page.jpg"
                    downloadTime = 2_100_000_000_000L + index * 3 + page
                    illustId = id
                    this.page = page
                    illustGson = json
                }
            }
        }
        val modes = listOf("inline", "mixed", "mixed-batch", "after-slim", "after-slim-batch")
        val finished = CountDownLatch(1)
        val phase = AtomicReference("init")
        thread(name = "work-meta-replay-watchdog", isDaemon = true) {
            while (!finished.await(10, TimeUnit.SECONDS)) {
                // Stack dumps suspend the whole VM on ART, so the heartbeat only reports progress.
                Log.i(TAG, "watchdog alive: ${phase.get()}")
            }
        }
        try {
            for (round in 0..3) {
                val order = modes.drop(round % modes.size) + modes.take(round % modes.size)
                for (mode in order) {
                    phase.set("round ${round + 1} $mode")
                    val result = one(app, seeds, tasks, mode)
                    val line = JSONObject()
                        .put("round", round + 1).put("mode", result.mode).put("seedRows", seeds.size)
                        .put("writes", tasks.size).put("reads", result.reads).put("p50Us", result.medianUs)
                        .put("p95Us", result.p95Us).put("mainWalBytes", result.walBytes)
                        .put("mainWalFrames", result.frameCount).put("writeMs", result.writeMs)
                        .put("stages", result.stages)
                    instrumentation.sendStatus(
                        2,
                        Bundle().apply {
                            putString("downloadValueReplayResult", line.toString())
                        }
                    )
                    Log.i(TAG, line.toString())
                }
            }
        } finally {
            finished.countDown()
        }
        // Drop leftovers from any round that timed out before its finally block could clean up.
        app.deleteDatabase("metadata-replay-main.db")
        app.deleteDatabase("metadata-replay-values-" + WorkMetadataStore.DATABASE_NAME)
    }

    private fun one(
        app: Context,
        seeds: List<DownloadEntity>,
        tasks: List<DownloadEntity>,
        mode: String,
    ): Result {
        val mainName = "metadata-replay-main.db"
        val prefix = "metadata-replay-values-"
        val valueName = prefix + WorkMetadataStore.DATABASE_NAME
        app.deleteDatabase(mainName)
        app.deleteDatabase(valueName)
        val valueContext = object : ContextWrapper(app) {
            override fun getDatabasePath(name: String): File = app.getDatabasePath(prefix + name)
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?) =
                app.openOrCreateDatabase(prefix + name, mode, factory)
            override fun openOrCreateDatabase(
                name: String,
                mode: Int,
                factory: SQLiteDatabase.CursorFactory?,
                errorHandler: DatabaseErrorHandler?,
            ) = app.openOrCreateDatabase(prefix + name, mode, factory, errorHandler)
        }
        val db = Room.databaseBuilder(app, AppDatabase::class.java, mainName)
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING).build()
        val dao = db.downloadDao()
        val metadata = DownloadMetadata(WorkMetadataStore(valueContext), dao)
        val wal = File(app.getDatabasePath(mainName).path + "-wal")
        val failures = AtomicReference<Throwable>()
        val ready = CountDownLatch(1)
        val start = CountDownLatch(1)
        val done = CountDownLatch(1)
        val readerDone = CountDownLatch(1)
        val times = mutableListOf<PageTiming>()
        var timedOut = false
        var writeNanos = 0L
        try {
            val seedRows = seeds.map { copy(it, it.illustGson) }
            dao.insertIgnoreAll(seedRows)
            Log.i(TAG, "mode $mode: seeded ${seedRows.size}")
            if (mode.startsWith("after-slim")) seedRows.forEach { checkNotNull(metadata.migrate(it)) }
            Log.i(TAG, "mode $mode: seeded rows ready")
            val sql = db.openHelper.writableDatabase
            fun readPage(index: Int): PageTiming {
                val pageStart = System.nanoTime()
                val cards = dao.getDoneCards(Params.NOVEL_KEY, null, 100, if (index % 4 == 3) 100 else 0)
                val records = dao.getDownloadsByFileNames(cards.map { it.fileName }).associateBy { it.fileName }
                val beforeMetadata = System.nanoTime()
                val timing = WorkMetadataStore.ReadTiming()
                val batchValues = if (mode.endsWith("-batch")) metadata.readPage(records.values, timing) else null
                for ((i, card) in cards.withIndex()) {
                    val row = checkNotNull(records[card.fileName])
                    val json = when {
                        mode == "inline" -> row.illustGson
                        batchValues != null -> batchValues[card.fileName]
                        else -> metadata.read(row, timing)
                    }
                    if (i < 12) check(JsonParser.parseString(json).isJsonObject)
                }
                val beforeCount = System.nanoTime()
                check(dao.countDoneCards(Params.NOVEL_KEY, null) > 0)
                val end = System.nanoTime()
                return PageTiming(
                    totalUs = (end - pageStart) / 1_000,
                    mainSqlUs = (beforeMetadata - pageStart + end - beforeCount) / 1_000,
                    valueSqlUs = timing.queryNanos / 1_000,
                    zstdUs = timing.decodeNanos / 1_000,
                    utf8Us = timing.textNanos / 1_000,
                    valueQueries = timing.queries.toLong(),
                )
            }
            repeat(10) { readPage(it) }
            Log.i(TAG, "mode $mode: prewarm done")
            val writer = thread(name = "work-meta-replay-writer", isDaemon = true) {
                try {
                    sql.query("PRAGMA wal_autocheckpoint=0").use { check(it.moveToFirst() && it.getInt(0) == 0) }
                    sql.query("PRAGMA wal_checkpoint(TRUNCATE)").use { check(it.moveToFirst() && it.getInt(0) == 0) }
                    ready.countDown()
                    start.await()
                    val t0 = System.nanoTime()
                    tasks.forEachIndexed { index, task ->
                        val row = copy(task, task.illustGson)
                        val stepStart = System.nanoTime()
                        if (mode == "inline") dao.insertDownload(row) else metadata.insert(row)
                        val stepMs = (System.nanoTime() - stepStart) / 1_000_000
                        if (index % 20 == 19 || stepMs > 100) {
                            Log.i(TAG, "$mode writer $index/${tasks.size} ${(System.nanoTime() - t0) / 1_000_000}ms step=${stepMs}ms")
                        }
                        Thread.sleep(9)
                    }
                    writeNanos = System.nanoTime() - t0
                } catch (error: Throwable) {
                    failures.compareAndSet(null, error)
                } finally {
                    ready.countDown()
                    done.countDown()
                }
            }
            check(ready.await(10, TimeUnit.SECONDS))
            val reader = thread(name = "work-meta-replay-reader", isDaemon = true) {
                try {
                    start.countDown()
                    var i = 0
                    while (done.count > 0) {
                        times += readPage(i++)
                        Thread.sleep(8)
                    }
                } catch (error: Throwable) {
                    failures.compareAndSet(null, error)
                } finally {
                    readerDone.countDown()
                }
            }
            // Value-store writes fsync once per record (synchronous=FULL), so the mixed/after-slim
            // runs can take an order of magnitude longer than the inline baseline. Do not cut them off.
            writer.join(90_000)
            timedOut = writer.isAlive || !readerDone.await(5, TimeUnit.SECONDS)
            if (timedOut) {
                error("Replay stalled in $mode: writer=${writer.state}, reader=${reader.state}")
            }
            reader.join()
            failures.get()?.let { throw AssertionError("Replay failed for $mode", it) }
            val mainWalBytes = wal.length()
            val frames = sql.query("PRAGMA wal_checkpoint(PASSIVE)").use { cursor ->
                check(cursor.moveToFirst())
                cursor.getLong(1)
            }
            val stored = dao.getDownloadsByFileNames(tasks.map { it.fileName })
            assertEquals(tasks.size, stored.size)
            if (mode != "inline") {
                assertTrue(stored.all { it.illustGson == null && it.metadataRevision == WorkMetadataStore.CURRENT })
                val expected = tasks.associate { it.fileName to it.illustGson }
                for (rows in listOf(dao.getDownloadsByFileNames(seedRows.map { it.fileName }), stored)) {
                    val batch = metadata.readPage(rows)
                    for (row in rows) assertEquals(metadata.read(row), batch[row.fileName])
                }
                assertEquals(expected, metadata.readPage(stored))
            }
            check(times.size >= 70)
            val ordered = times.sortedBy { it.totalUs }
            val p95Index = times.size * 95 / 100
            val tail = ordered.drop(p95Index)
            val stages = JSONObject()
            for ((name, value) in listOf<Pair<String, (PageTiming) -> Long>>(
                "mainSqlUs" to { it.mainSqlUs },
                "valueSqlUs" to { it.valueSqlUs },
                "zstdUs" to { it.zstdUs },
                "utf8Us" to { it.utf8Us },
                "valueQueries" to { it.valueQueries },
            )) {
                val samples = times.map(value).sorted()
                stages.put(
                    name,
                    JSONObject()
                        .put("p50", samples[times.size / 2])
                        .put("p95", samples[p95Index])
                        .put("slowestPagesMean", tail.map(value).average())
                )
            }
            return Result(
                mode,
                times.size,
                ordered[times.size / 2].totalUs,
                ordered[p95Index].totalUs,
                mainWalBytes,
                frames,
                writeNanos / 1_000_000,
                stages,
            )
        } finally {
            if (!timedOut) {
                db.close()
                app.deleteDatabase(mainName)
                app.deleteDatabase(valueName)
            }
        }
    }

    private fun copy(source: DownloadEntity, json: String?) = DownloadEntity().apply {
        fileName = source.fileName
        filePath = source.filePath
        downloadTime = source.downloadTime
        illustId = source.illustId
        page = source.page
        illustGson = json
    }

    private companion object {
        const val TAG = "DownloadValueReplay"
    }
}
