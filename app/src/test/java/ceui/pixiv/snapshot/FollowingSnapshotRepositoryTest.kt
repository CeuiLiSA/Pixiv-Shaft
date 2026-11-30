package ceui.pixiv.snapshot

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.room.Room
import ceui.lisa.activities.Shaft
import ceui.lisa.database.AppDatabase
import ceui.loxia.User
import ceui.pixiv.api.model.UserPreview
import ceui.pixiv.db.mirror.BookmarkMirrorMapper
import ceui.pixiv.db.mirror.BookmarkShelf
import ceui.pixiv.db.mirror.MirrorContentType
import ceui.pixiv.db.mirror.MirrorRestrict
import com.google.gson.Gson
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class FollowingSnapshotRepositoryTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var db: AppDatabase
    private lateinit var repository: FollowingSnapshotRepository
    private var previousGson: Gson? = null
    private val publicShelf = BookmarkShelf(1L, MirrorContentType.USER, MirrorRestrict.PUBLIC)
    private val privateShelf = publicShelf.copy(restrict = MirrorRestrict.PRIVATE)
    private val dao get() = db.bookmarkMirrorDao()

    @Before
    fun setUp() {
        previousGson = Shaft.sGson
        Shaft.sGson = Gson()
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        repository = FollowingSnapshotRepository(temp.root)
    }

    @After
    fun tearDown() {
        db.close()
        Shaft.sGson = previousGson
    }

    @Test
    fun `capture preserves authors across a page boundary and distinguishes missing from empty`() {
        dao.insertRows((1L..130L).map { row(publicShelf, it) })
        assertFalse(repository.save(1L, null, null, dao, automatic = false, createInitial = true))
        assertTrue(repository.save(1L, publicShelf, null, dao, automatic = false, createInitial = true))
        val first = repository.history(1L, null)
        assertEquals((130L downTo 1L).toList(), first.snapshot?.publicAuthors?.map { it.id })
        assertEquals(FollowingSnapshotAuthor(130L, "Author 130", "account130"), first.snapshot?.publicAuthors?.first())
        assertNull(first.snapshot?.privateAuthors)

        dao.clearShelf(publicShelf.key)
        assertTrue(repository.save(1L, publicShelf, privateShelf, dao, automatic = true, createInitial = false))
        val latest = repository.history(1L, null)
        assertEquals(emptyList<FollowingSnapshotAuthor>(), latest.snapshot?.publicAuthors)
        assertEquals(emptyList<FollowingSnapshotAuthor>(), latest.snapshot?.privateAuthors)
        assertEquals(first.snapshot, repository.history(1L, first.selected?.id).snapshot)
    }

    @Test
    fun `automatic capture follows membership and ignores metadata reorder or temporary mirror loss`() {
        dao.insertRows(listOf(row(publicShelf, 10L), row(publicShelf, 20L)))
        assertFalse(repository.save(1L, publicShelf, privateShelf, dao, automatic = true, createInitial = false))
        assertTrue(repository.save(1L, publicShelf, privateShelf, dao, automatic = true, createInitial = true))

        dao.insertRows(listOf(row(publicShelf, 10L).copy(authorName = "Renamed", bookmarkSeq = 1)))
        assertFalse(repository.save(1L, publicShelf, null, dao, automatic = true, createInitial = true))
        assertFalse(repository.save(1L, null, privateShelf, dao, automatic = true, createInitial = true))

        dao.deleteTarget(1L, MirrorContentType.USER.code, 20L)
        dao.insertRows(listOf(row(publicShelf, 30L)))
        assertTrue(repository.save(1L, publicShelf, privateShelf, dao, automatic = true, createInitial = false))
        dao.deleteTarget(1L, MirrorContentType.USER.code, 30L)
        dao.insertRows(listOf(row(privateShelf, 30L)))
        assertTrue(repository.save(1L, publicShelf, privateShelf, dao, automatic = true, createInitial = false))
        val history = repository.history(1L, null)
        assertEquals(3, history.records.size)
        assertEquals(listOf(10L), history.snapshot?.publicAuthors?.map { it.id })
        assertEquals(listOf(30L), history.snapshot?.privateAuthors?.map { it.id })
    }

    @Test
    fun `manual and automatic share the latest fifty entries per account`() {
        val otherShelf = publicShelf.copy(ownerUid = 2)
        assertTrue(repository.save(2L, otherShelf, null, dao, automatic = false, createInitial = true))
        assertTrue(repository.save(1L, publicShelf, null, dao, automatic = true, createInitial = true))
        val oldest = checkNotNull(repository.history(1L, null).selected).id
        repeat(50) {
            assertTrue(repository.save(1L, publicShelf, null, dao, automatic = false, createInitial = true))
        }
        val interrupted = File(temp.root, "1/${Long.MAX_VALUE}.json.new").apply { writeText("{") }
        val history = repository.history(1L, oldest)
        assertFalse(interrupted.exists())
        assertEquals(50, history.records.size)
        assertEquals(50, File(temp.root, "1").listFiles()?.size)
        assertFalse(history.records.any { it.id == oldest })
        assertEquals(history.records.first(), history.selected)
        assertFalse(checkNotNull(history.snapshot).automatic)

        val expired = FollowingSnapshotArchiveData(3, 1, FollowingSnapshot(emptyList(), null, false))
        assertEquals(FollowingSnapshotImportResult.OUTSIDE_RETENTION, repository.import(1L, expired))
        repository.purge(1L)
        assertTrue(repository.history(1L, null).records.isEmpty())
        assertEquals(1, repository.history(2L, null).records.size)
    }

    @Test
    fun `round trip preserves both sides and source across accounts with independent deletion`() {
        dao.insertRows(listOf(row(publicShelf, 10), row(privateShelf, 20)))
        assertTrue(repository.save(1L, publicShelf, privateShelf, dao, automatic = true, createInitial = true))
        val source = checkNotNull(repository.history(1L, null).selected)
        val data = repository.export(1L, source.id)
        val bytes = ByteArrayOutputStream().also { FollowingSnapshotArchive.write(it, data) }.toByteArray()
        val imported = FollowingSnapshotArchive.read(ByteArrayInputStream(bytes))
        assertEquals(data, imported)
        assertTrue(FollowingSnapshotArchive.fileName(data.sourceUid, data.capturedAt).endsWith(".shaftfollow"))
        assertEquals(FollowingSnapshotImportResult.DUPLICATE, repository.import(1L, imported))
        assertEquals(FollowingSnapshotImportResult.ADDED, repository.import(2L, imported))
        assertEquals(FollowingSnapshotImportResult.DUPLICATE, repository.import(2L, imported))

        val summary = repository.summaries(2L).single()
        assertEquals(1L, summary.record.sourceUid)
        assertEquals(source.capturedAt, summary.record.capturedAt)
        assertTrue(summary.record.imported)
        assertEquals(true, summary.automatic)
        assertEquals(1, summary.publicCount)
        assertEquals(1, summary.privateCount)
        assertEquals(data, repository.export(2L, summary.record.id))
        assertEquals(1, repository.delete(2L, setOf(summary.record.id)))
        assertTrue(repository.history(2L, null).records.isEmpty())
        assertEquals(source, repository.history(1L, null).selected)
    }

    @Test
    fun `imported snapshots never replace the local automatic comparison baseline`() {
        dao.insertRows(listOf(row(publicShelf, 10)))
        assertTrue(repository.save(1L, publicShelf, null, dao, automatic = true, createInitial = true))
        val local = checkNotNull(repository.history(1L, null).selected)
        val foreign = FollowingSnapshotArchiveData(
            2,
            local.capturedAt + 1,
            FollowingSnapshot(listOf(FollowingSnapshotAuthor(20, "Other", null)), null, false),
        )
        assertEquals(FollowingSnapshotImportResult.ADDED, repository.import(1L, foreign))
        assertTrue(checkNotNull(repository.history(1L, null).selected).imported)
        assertFalse(repository.save(1L, publicShelf, null, dao, automatic = true, createInitial = true))
        assertEquals(2, repository.history(1L, null).records.size)
    }

    @Test
    fun `following archive rejects work archives and invalid roster data`() {
        val workArchive = ByteArrayOutputStream().also { output ->
            ZipOutputStream(output).use { zip -> zip.putNextEntry(ZipEntry("manifest.json")) }
        }.toByteArray()
        assertThrows(SnapshotException::class.java) { FollowingSnapshotArchive.read(ByteArrayInputStream(workArchive)) }

        val duplicate = FollowingSnapshotAuthor(7, "Duplicate", null)
        val malformed = FollowingSnapshotArchiveData(1, 2, FollowingSnapshot(listOf(duplicate, duplicate), null, false))
        val bytes = ByteArrayOutputStream().also { FollowingSnapshotArchive.write(it, malformed) }.toByteArray()
        assertThrows(SnapshotException::class.java) { FollowingSnapshotArchive.read(ByteArrayInputStream(bytes)) }
    }

    @Test
    fun `write to uri requests truncating mode and falls back when provider rejects wt`() {
        val target = temp.newFile("overwrite.shaftfollow").apply { writeBytes(ByteArray(16 * 1024) { 0x5A }) }
        val modes = mutableListOf<String>()
        var rejectWt = false
        val provider = object : ContentProvider() {
            override fun onCreate(): Boolean = true
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
            override fun getType(uri: Uri): String? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                modes += mode
                if (rejectWt && mode == "wt") throw UnsupportedOperationException("wt unsupported")
                val parsed = if (mode == "wt") {
                    ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_TRUNCATE
                } else {
                    ParcelFileDescriptor.MODE_WRITE_ONLY
                }
                return ParcelFileDescriptor.open(target, parsed)
            }
        }
        val app = RuntimeEnvironment.getApplication()
        val authority = "ceui.pixiv.snapshot.test.overwrite"
        provider.attachInfo(app, ProviderInfo().apply { this.authority = authority })
        ShadowContentResolver.registerProviderInternal(authority, provider)
        val uri = Uri.parse("content://$authority/export.shaftfollow")
        val data = FollowingSnapshotArchiveData(
            sourceUid = 1L,
            capturedAt = 2L,
            snapshot = FollowingSnapshot(listOf(FollowingSnapshotAuthor(10L, "Author", "acct")), null, false),
        )

        FollowingSnapshotArchive.write(app, uri, data)
        assertEquals(listOf("wt"), modes)
        assertTrue(target.length() < 4096)
        ZipFile(target).use { zip ->
            assertEquals(1, zip.size())
            assertEquals("following-snapshot.json", zip.entries().nextElement().name)
        }
        assertEquals(data, FollowingSnapshotArchive.read(target.inputStream()))

        modes.clear()
        rejectWt = true
        target.writeBytes(ByteArray(0))
        FollowingSnapshotArchive.write(app, uri, data)
        assertEquals(listOf("wt", "w"), modes)
        assertEquals(data, FollowingSnapshotArchive.read(target.inputStream()))
    }

    private fun row(shelf: BookmarkShelf, id: Long) = BookmarkMirrorMapper.fromUserPreview(
        shelf,
        UserPreview(user = User(id = id, name = "Author $id", account = "account$id")),
        bookmarkSeq = 0L,
        generation = 1,
        now = 1L,
    ).row
}
