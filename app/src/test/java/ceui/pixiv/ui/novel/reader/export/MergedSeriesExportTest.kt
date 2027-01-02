package ceui.pixiv.ui.novel.reader.export

import android.app.Application
import android.net.Uri
import androidx.core.net.toFile
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import ceui.lisa.database.AppDatabase
import ceui.lisa.database.MergedSeriesExportDao
import ceui.lisa.database.MergedSeriesExportRecord
import ceui.pixiv.download.Downloads
import ceui.pixiv.download.backend.StorageBackend
import ceui.pixiv.download.config.BucketDefaults
import ceui.pixiv.download.config.DownloadConfig
import ceui.pixiv.download.config.OverwritePolicy
import ceui.pixiv.download.config.StorageChoice
import ceui.pixiv.download.model.Bucket
import ceui.pixiv.download.model.RelativePath
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class MergedSeriesExportTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun `skip updates the verified old collection when a chapter is added`() = runBlocking<Unit> {
        verifyAppend(OverwritePolicy.Skip, keepOriginal = false)
    }

    @Test
    fun `replace updates the verified old collection when a chapter is added`() = runBlocking<Unit> {
        verifyAppend(OverwritePolicy.Replace, keepOriginal = false)
    }

    @Test
    fun `rename appends to a copy and keeps the original bytes`() = runBlocking<Unit> {
        verifyAppend(OverwritePolicy.Rename, keepOriginal = true)
    }

    @Test
    fun `skip reuses an unchanged collection and restores a missing file`() = runBlocking<Unit> {
        val fixture = Fixture(OverwritePolicy.Skip)
        val first = fixture.export("one", "two")
        val unchanged = fixture.export("one", "two")
        assertTrue("A readable committed record should be reused", unchanged.reused)
        assertEquals(first.uri, unchanged.uri)

        assertTrue(first.uri.toFile().delete())
        val repaired = fixture.export("one", "two")
        assertFalse(repaired.reused)
        assertTrue(repaired.uri.toFile().readText().contains("two"))
    }

    @Test
    fun `an edited old chapter rebuilds the collection instead of appending stale content`() = runBlocking<Unit> {
        val fixture = Fixture(OverwritePolicy.Skip)
        fixture.export("original chapter", "two")

        val updated = fixture.export("edited chapter", "two", "three").uri.toFile().readText()

        assertTrue(updated.contains("edited chapter"))
        assertFalse(updated.contains("original chapter"))
    }

    @Test
    fun `write failure preserves the original and leaves the update retryable`() = runBlocking<Unit> {
        val fixture = Fixture(OverwritePolicy.Replace)
        val old = fixture.export("one", "two").uri.toFile()
        val original = old.readText()
        val failure = IOException("simulated storage write failure")
        fixture.failure = failure

        try {
            fixture.export("one", "two", "three")
            error("A failed write returned a completion result")
        } catch (e: IOException) {
            assertSame(failure, e)
        }

        assertEquals(original, old.readText())
        assertEquals(listOf(old), fixture.directory.listFiles()!!.toList())
        fixture.failure = null
        val retried = fixture.export("one", "two", "three")
        assertTrue(retried.uri.toFile().readText().contains("three"))
        assertEquals(old, retried.uri.toFile())
        assertEquals(old.name, retried.filename)
    }

    @Test
    fun `an untracked file with the requested name is preserved`() = runBlocking<Unit> {
        val fixture = Fixture(OverwritePolicy.Skip)
        val legacy = File(fixture.directory, "series.txt").apply { writeText("legacy bytes") }

        val result = fixture.export("one", "two")
        assertNotEquals(legacy, result.uri.toFile())
        assertEquals("legacy bytes", legacy.readText())
        assertTrue(result.uri.toFile().readText().contains("two"))
    }

    @Test
    fun `epub copies the old chapter and repacks the table of contents`() = runBlocking<Unit> {
        val fixture = Fixture(OverwritePolicy.Rename, ExportFormat.Epub)
        val first = fixture.export("one", "two").uri.toFile()
        val original = first.readBytes()
        val updated = fixture.export("one", "two", "three").uri.toFile()
        assertTrue(original.contentEquals(first.readBytes()))
        ZipFile(updated).use { zip ->
            val xhtml = zip.getInputStream(zip.getEntry("OEBPS/content.xhtml")).bufferedReader().use { it.readText() }
            val toc = zip.getInputStream(zip.getEntry("OEBPS/toc.ncx")).bufferedReader().use { it.readText() }
            assertTrue(xhtml.contains("one") && xhtml.contains("three"))
            assertTrue(toc.contains("#ch3"))
        }
    }

    @Test
    fun `failure to publish written bytes does not complete or retire the original`() = runBlocking<Unit> {
        val fixture = Fixture(OverwritePolicy.Skip)
        val old = fixture.export("one", "two").uri.toFile()
        val failure = IOException("simulated publication failure")
        fixture.finishFailure = failure

        try {
            fixture.export("one", "two", "three")
            error("Unpublished bytes returned a completion result")
        } catch (e: IOException) {
            assertSame(failure, e)
        }

        assertEquals(listOf(old), fixture.directory.listFiles()!!.toList())
        assertFalse(old.readText().contains("three"))
    }

    @Test
    fun `migration 54 to 55 allows pending and committed rows for the same export`() {
        val configuration = SupportSQLiteOpenHelper.Configuration.builder(RuntimeEnvironment.getApplication())
            .callback(object : SupportSQLiteOpenHelper.Callback(54) {
                override fun onCreate(db: SupportSQLiteDatabase) = Unit
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            }).build()
        FrameworkSQLiteOpenHelperFactory().create(configuration).use { helper ->
            val db = helper.writableDatabase
            AppDatabase.migrations().single { it.startVersion == 54 && it.endVersion == 55 }.migrate(db)
            db.execSQL("INSERT INTO merged_series_export VALUES ('series',0,'old','h','c','oldDigest')")
            db.execSQL("INSERT INTO merged_series_export VALUES ('series',1,'new','h','c,d','newDigest')")
            db.query("SELECT uri FROM merged_series_export ORDER BY pending").use { result ->
                assertTrue(result.moveToNext())
                assertEquals("old", result.getString(0))
                assertTrue(result.moveToNext())
                assertEquals("new", result.getString(0))
                assertFalse(result.moveToNext())
            }
        }
    }

    @Test
    fun `migration 55 to 56 preserves legacy exports and indexes supplements`() {
        val configuration = SupportSQLiteOpenHelper.Configuration.builder(RuntimeEnvironment.getApplication())
            .callback(object : SupportSQLiteOpenHelper.Callback(54) {
                override fun onCreate(db: SupportSQLiteDatabase) = Unit
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            }).build()
        FrameworkSQLiteOpenHelperFactory().create(configuration).use { helper ->
            val db = helper.writableDatabase
            val migrations = AppDatabase.migrations().associateBy { it.startVersion }
            migrations.getValue(54).migrate(db)
            db.execSQL("INSERT INTO merged_series_export VALUES ('series',0,'old','h','c','oldDigest')")
            migrations.getValue(55).migrate(db)
            db.query("SELECT uri, chapterIds, supplementFor FROM merged_series_export").use {
                assertTrue(it.moveToFirst())
                assertEquals("old", it.getString(0))
                assertTrue(it.isNull(1))
                assertTrue(it.isNull(2))
            }
            db.execSQL(
                "INSERT INTO merged_series_export (scope,pending,uri,headerDigest,chapterDigests,fileDigest,chapterIds,supplementFor) " +
                    "VALUES ('supplement',0,'new','h','c','newDigest','102','series')"
            )
            db.query("SELECT chapterIds FROM merged_series_export WHERE supplementFor = 'series'").use {
                assertTrue(it.moveToFirst())
                assertEquals("102", it.getString(0))
            }
        }
    }

    @Test
    fun `a per-run policy and a publication failure exercise the real export without changing settings`() = runBlocking<Unit> {
        val fixture = Fixture(OverwritePolicy.Replace)
        val original = fixture.export("one", "two").uri.toFile()
        val initial = original.readText()
        val failure = IOException("debug publication test")

        try {
            fixture.export("one", "two", "three", beforePublish = { throw failure })
            error("An interrupted publication returned a completion result")
        } catch (e: IOException) {
            assertSame(failure, e)
        }
        assertEquals(listOf(original), fixture.directory.listFiles()!!.toList())
        assertEquals(initial, original.readText())

        val updated = fixture.export("one", "two", "three", overwrite = OverwritePolicy.Rename)
        assertTrue(updated.uri.toFile().readText().contains("three"))
        assertEquals(initial, original.readText())
    }

    @Test
    fun `skip and replace honor a filename template that changes after adding chapters`() = runBlocking<Unit> {
        for (policy in listOf(OverwritePolicy.Skip, OverwritePolicy.Replace)) {
            val fixture = Fixture(policy)
            val original = fixture.export("one", "two", filename = "series-2.txt").uri.toFile()
            val updated = fixture.export("one", "two", "three", filename = "series-3.txt")

            assertEquals("series-3.txt", updated.filename)
            assertTrue(updated.uri.toFile().readText().contains("three"))
            assertFalse(original.exists())
        }
    }

    @Test
    fun `skip recovers the original name when indexing the renamed file was interrupted`() = runBlocking<Unit> {
        val fixture = Fixture(OverwritePolicy.Skip)
        val original = fixture.export("one", "two").uri.toFile()
        val failure = IOException("simulated database failure after renaming")
        fixture.recordFailure = failure
        try {
            fixture.export("one", "two", "three")
            error("A failed record commit returned a completion result")
        } catch (e: IOException) {
            assertSame(failure, e)
        }

        assertEquals(listOf(original), fixture.directory.listFiles()!!.toList())
        assertTrue(original.readText().contains("three"))
        fixture.recordFailure = null

        val recovered = fixture.export("one", "two", "three")
        assertTrue(recovered.reused)
        assertEquals(original, recovered.uri.toFile())
    }

    private suspend fun verifyAppend(policy: OverwritePolicy, keepOriginal: Boolean) {
        val fixture = Fixture(policy)
        val first = fixture.export("one", "two").uri.toFile()
        val original = first.readText()

        val result = fixture.export("one", "two", "three")
        val latest = result.uri.toFile().readText()
        assertTrue(latest.startsWith(original))
        assertTrue(latest.contains("第3章"))
        assertTrue(latest.contains("three"))
        if (keepOriginal) {
            assertNotEquals(first, result.uri.toFile())
            assertEquals(original, first.readText())
        } else {
            assertEquals(first, result.uri.toFile())
            assertEquals(first.name, result.filename)
        }
        assertEquals(if (keepOriginal) 2 else 1, fixture.directory.listFiles()!!.size)
    }

    private inner class Fixture(policy: OverwritePolicy, private val format: ExportFormat = ExportFormat.Txt) {
        val directory: File = temporary.newFolder()
        var failure: IOException? = null
        var finishFailure: IOException? = null
        var recordFailure: IOException? = null
        private val storage = StorageChoice.MediaStore(StorageChoice.MediaStore.Collection.Downloads)
        private val config = DownloadConfig(defaults = BucketDefaults("series", storage, policy))
        private val backend = object : StorageBackend {
            override fun open(relPath: RelativePath, mime: String): StorageBackend.WriteHandle {
                val file = File(directory, relPath.filename)
                check(file.createNewFile())
                val stream = file.outputStream()
                val injected = failure
                val output = if (injected == null) {
                    stream
                } else {
                    object : OutputStream() {
                        override fun write(value: Int) {
                            stream.write(value)
                            throw injected
                        }

                        override fun close() = stream.close()
                    }
                }
                return StorageBackend.WriteHandle(
                    // Use a real file URI even when Robolectric runs on a Windows drive.
                    Uri.parse(file.toURI().toASCIIString()),
                    output,
                    onFinish = { finishFailure?.let { throw it } },
                    onAbort = { file.delete() },
                )
            }

            override fun exists(relPath: RelativePath): Boolean = File(directory, relPath.filename).exists()

            override fun findExistingUri(relPath: RelativePath): Uri? =
                File(directory, relPath.filename).takeIf { it.isFile }?.let { Uri.parse(it.toURI().toASCIIString()) }

            override fun delete(relPath: RelativePath): Boolean = error("The old file must be retired by its verified URI")
            override fun replace(relPath: RelativePath, mime: String): StorageBackend.WriteHandle =
                error("Opening the existing file for writing could truncate it")
        }
        private val records = mutableMapOf<Pair<String, Boolean>, MergedSeriesExportRecord>()
        private val dao = object : MergedSeriesExportDao {
            override suspend fun find(scope: String, pending: Boolean) = records[scope to pending]

            override suspend fun supplements(scope: String) = records.values.filter { it.supplementFor == scope }
            override suspend fun put(record: MergedSeriesExportRecord) {
                if (!record.pending) recordFailure?.let { throw it }
                records[record.scope to record.pending] = record
            }

            override suspend fun clearPending(scope: String) {
                records.remove(scope to true)
            }
        }
        private val exporter = MergedSeriesExport(
            RuntimeEnvironment.getApplication(),
            dao,
            Downloads(config) { backend },
        ) { config.resolve(Bucket.NovelSeries) }

        suspend fun export(
            vararg texts: String,
            filename: String = "series.${format.extension}",
            overwrite: OverwritePolicy? = null,
            beforePublish: (() -> Unit)? = null,
        ): MergedSeriesExportResult {
            val chapters = texts.mapIndexed { index, text ->
                MergedChapter.numbered(index + 1, "Chapter ${index + 1}", text, null)
            }
            val result = exporter.export(
                accountId = 10,
                seriesId = 50,
                format = format,
                destination = RelativePath.parse(filename),
                content = MergedNovelContent("Series", null, null, null, chapters, "series-50"),
                chapterIds = chapters.indices.map { it.toLong() + 100 },
                partial = false,
                forceExport = false,
                checkSession = {},
                overwrite = overwrite,
                beforePublish = beforePublish,
                onImage = { _, _ -> },
            )
            assertEquals(1, records.size)
            val committed = records.values.single()
            assertFalse(committed.pending)
            assertEquals(result.uri.toString(), committed.uri)
            assertTrue(Uri.parse(committed.uri).toFile().canRead())
            return result
        }
    }
}
