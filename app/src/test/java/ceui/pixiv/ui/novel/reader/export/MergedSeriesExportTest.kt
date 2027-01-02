package ceui.pixiv.ui.novel.reader.export

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.core.net.toFile
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import ceui.lisa.database.AppDatabase
import ceui.lisa.database.MergedSeriesExportDao
import ceui.lisa.database.MergedSeriesExportRecord
import ceui.pixiv.api.model.WebNovel
import ceui.pixiv.download.Downloads
import ceui.pixiv.download.backend.StorageBackend
import ceui.pixiv.download.config.BucketDefaults
import ceui.pixiv.download.config.DownloadConfig
import ceui.pixiv.download.config.OverwritePolicy
import ceui.pixiv.download.config.StorageChoice
import ceui.pixiv.download.model.Bucket
import ceui.pixiv.download.model.RelativePath
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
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
    fun `migration 54 to 55 creates the complete export schema`() {
        val configuration = SupportSQLiteOpenHelper.Configuration.builder(RuntimeEnvironment.getApplication())
            .callback(object : SupportSQLiteOpenHelper.Callback(54) {
                override fun onCreate(db: SupportSQLiteDatabase) = Unit
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            }).build()
        FrameworkSQLiteOpenHelperFactory().create(configuration).use { helper ->
            val db = helper.writableDatabase
            AppDatabase.migrations().single { it.startVersion == 54 && it.endVersion == 55 }.migrate(db)
            db.execSQL(
                "INSERT INTO merged_series_export (scope, pending, uri, headerDigest, chapterDigests, fileDigest, chapterIds) " +
                    "VALUES ('series',0,'old','h','c','oldDigest','100')"
            )
            db.execSQL(
                "INSERT INTO merged_series_export " +
                    "(scope, pending, uri, headerDigest, chapterDigests, fileDigest, chapterIds, replacesUri) " +
                    "VALUES ('series',1,'new','h','c,d','newDigest','100,101','old')"
            )
            db.execSQL(
                "INSERT INTO merged_series_export " +
                    "(scope, pending, uri, headerDigest, chapterDigests, fileDigest, chapterIds, supplementFor) " +
                    "VALUES ('supplement',0,'extra','h','e','extraDigest','102','series')"
            )
            db.query("SELECT uri, replacesUri FROM merged_series_export WHERE scope = 'series' ORDER BY pending").use {
                assertTrue(it.moveToNext())
                assertEquals("old", it.getString(0))
                assertTrue(it.isNull(1))
                assertTrue(it.moveToNext())
                assertEquals("new", it.getString(0))
                assertEquals("old", it.getString(1))
                assertFalse(it.moveToNext())
            }
            db.query("SELECT chapterIds FROM merged_series_export WHERE supplementFor = 'series'").use {
                assertTrue(it.moveToFirst())
                assertEquals("102", it.getString(0))
            }
            db.query("PRAGMA index_info('index_merged_series_export_supplementFor')").use {
                assertTrue(it.moveToFirst())
                assertEquals("supplementFor", it.getString(2))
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

    @Test
    fun `canceled incremental update does not block later main collection append`() = runBlocking<Unit> {
        val fixture = Fixture(OverwritePolicy.Skip)
        val initial = fixture.export("one", "two").uri.toFile()

        val catalogue = listOf(100L, 101L, 102L, 103L)
        val firstSync = fixture.planSync(catalogue, filename = "series.txt")
        assertEquals(listOf(2, 3), firstSync.missing)

        val partial = fixture.exportIncremental(
            sync = firstSync,
            catalogue = catalogue,
            chapters = listOf(102L to MergedChapter.numbered(3, "Chapter 3", "three")),
            partial = true,
            filename = "series.txt",
        )
        assertEquals("3", partial.supplementRange)
        assertTrue(partial.uri.toFile().readText().contains("three"))
        assertTrue("Partial cancel must not be committed as a verified supplement", fixture.supplements().isEmpty())

        val retrySync = fixture.planSync(catalogue, filename = "series.txt")
        assertEquals(listOf(2, 3), retrySync.missing)
        val completed = fixture.exportIncremental(
            sync = retrySync,
            catalogue = catalogue,
            chapters = listOf(
                102L to MergedChapter.numbered(3, "Chapter 3", "three"),
                103L to MergedChapter.numbered(4, "Chapter 4", "four"),
            ),
            partial = false,
            filename = "series.txt",
        )
        assertEquals(null, completed.supplementRange)
        assertEquals(initial, completed.uri.toFile())
        val finalText = initial.readText()
        assertTrue(finalText.contains("one") && finalText.contains("three") && finalText.contains("four"))
    }

    @Test
    fun `epub export degrades unresolvable image references instead of failing`() = runBlocking<Unit> {
        val fixture = Fixture(OverwritePolicy.Skip, ExportFormat.Epub)
        val result = fixture.exportWithChapters(
            listOf(
                100L to MergedChapter.numbered(
                    1,
                    "Chapter 1",
                    "before\n[pixivimage:999999]\nafter",
                    WebNovel(text = "before\n[pixivimage:999999]\nafter"),
                ),
            ),
        )
        ZipFile(result.uri.toFile()).use { zip ->
            val xhtml = zip.getInputStream(zip.getEntry("OEBPS/content.xhtml")).bufferedReader().use { it.readText() }
            assertTrue(xhtml.contains("before") && xhtml.contains("after"))
            assertTrue(xhtml.contains("[图片 pixiv 999999:"))
        }
    }

    @Test
    fun `recovery handles deleted SAF document without misnaming a chapter-count file`() = runBlocking<Unit> {
        val authority = "ceui.pixiv.test.deleted.saf"
        val deletedOldUri = Uri.parse("content://$authority/document/series-2.txt")
        Robolectric.buildContentProvider(DeletedSafProvider::class.java).create(authority)

        val fixture = Fixture(OverwritePolicy.Skip)
        val first = fixture.export("one", "two", filename = "series-2.txt")
        val committed = fixture.committedRecord()
        val stagedFile = File(fixture.directory, "series-3.txt").apply { writeText("recovered 3 chapters") }
        val stagedDigest = fixture.sha256(stagedFile)
        fixture.putRecord(
            committed.copy(
                pending = true,
                uri = stagedFile.toURI().toASCIIString(),
                fileDigest = stagedDigest,
                chapterDigests = "${committed.chapterDigests},d3",
                chapterIds = "100,101,102",
                replacesUri = deletedOldUri.toString(),
            ),
        )
        assertTrue(first.uri.toFile().delete())

        val sync = fixture.planSync(listOf(100L, 101L, 102L, 103L), filename = "series-4.txt")
        assertNotNull(sync.original)
        assertEquals(listOf(100L, 101L, 102L), sync.originalIds)
        assertTrue("Recovered 3-chapter file must keep its own filename", stagedFile.exists())
        assertFalse("Must not rename 3-chapter file to 4-chapter filename", File(fixture.directory, "series-4.txt").exists())
        assertEquals(stagedFile, Uri.parse(sync.original!!.uri).toFile())
    }

    @Test
    fun `recovery restores collision filename after original deletion and retires abandoned sibling on edit`() =
        runBlocking<Unit> {
            val fixture = Fixture(OverwritePolicy.Skip)
            val original = fixture.export("one", "two", filename = "series.txt").uri.toFile()
            val committed = fixture.committedRecord()

            // Case 1: original was edited on disk before recovery -> abandoned sibling must be retired.
            original.writeText("user edited original")
            val abandoned = File(fixture.directory, "series (1).txt").apply { writeText("staged new") }
            fixture.putRecord(
                committed.copy(
                    pending = true,
                    uri = abandoned.toURI().toASCIIString(),
                    fileDigest = fixture.sha256(abandoned),
                    chapterDigests = "${committed.chapterDigests},d3",
                    chapterIds = "100,101,102",
                    replacesUri = committed.uri,
                ),
            )
            val afterEdit = fixture.planSync(listOf(100L, 101L, 102L), filename = "series.txt")
            assertEquals(listOf(100L, 101L), afterEdit.originalIds)
            assertFalse("Abandoned staged sibling should be cleaned up", abandoned.exists())
            assertTrue(original.exists())

            // Case 2: original is already gone (originalName == null) and sibling is a collision copy -> restore name.
            assertTrue(original.delete())
            val sibling = File(fixture.directory, "series (1).txt").apply { writeText("recovered sibling") }
            val authority = "ceui.pixiv.test.deleted.collision"
            Robolectric.buildContentProvider(DeletedSafProvider::class.java).create(authority)
            fixture.putRecord(
                committed.copy(
                    pending = true,
                    uri = sibling.toURI().toASCIIString(),
                    fileDigest = fixture.sha256(sibling),
                    chapterDigests = "${committed.chapterDigests},d3",
                    chapterIds = "100,101,102",
                    replacesUri = "content://$authority/document/series.txt",
                ),
            )
            val recovered = fixture.planSync(listOf(100L, 101L, 102L), filename = "series.txt")
            assertEquals(listOf(100L, 101L, 102L), recovered.originalIds)
            assertTrue(original.exists())
            assertFalse(sibling.exists())
            assertEquals("recovered sibling", original.readText())
        }

    class DeletedSafProvider : ContentProvider() {
        override fun onCreate() = true
        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? = null
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            throw FileNotFoundException("deleted: $uri")
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = 0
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

        fun committedRecord(): MergedSeriesExportRecord =
            records.values.single { !it.pending && it.supplementFor == null }

        fun supplements(): List<MergedSeriesExportRecord> =
            records.values.filter { it.supplementFor != null }

        fun putRecord(record: MergedSeriesExportRecord) {
            records[record.scope to record.pending] = record
        }

        fun sha256(file: File): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            digest.update(file.readBytes())
            return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }

        suspend fun planSync(
            catalogue: List<Long>,
            filename: String = "series.${format.extension}",
        ): MergedSeriesSync = exporter.planSync(
            accountId = 10,
            seriesId = 50,
            format = format,
            target = MergedSeriesExportTarget(RelativePath.parse(filename)),
            catalogue = catalogue,
        )

        suspend fun exportIncremental(
            sync: MergedSeriesSync,
            catalogue: List<Long>,
            chapters: List<Pair<Long, MergedChapter>>,
            partial: Boolean,
            filename: String = "series.${format.extension}",
        ): MergedSeriesExportResult = exporter.export(
            accountId = 10,
            seriesId = 50,
            format = format,
            destination = RelativePath.parse(filename),
            content = MergedNovelContent("Series", null, null, null, chapters.map { it.second }, "series-50"),
            chapterIds = chapters.map { it.first },
            partial = partial,
            forceExport = false,
            checkSession = {},
            sync = sync,
            catalogue = catalogue,
            onImage = { _, _ -> },
        )

        suspend fun exportWithChapters(
            chapters: List<Pair<Long, MergedChapter>>,
            filename: String = "series.${format.extension}",
        ): MergedSeriesExportResult = exporter.export(
            accountId = 10,
            seriesId = 50,
            format = format,
            destination = RelativePath.parse(filename),
            content = MergedNovelContent("Series", null, null, null, chapters.map { it.second }, "series-50"),
            chapterIds = chapters.map { it.first },
            partial = false,
            forceExport = false,
            checkSession = {},
            onImage = { _, _ -> },
        )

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
