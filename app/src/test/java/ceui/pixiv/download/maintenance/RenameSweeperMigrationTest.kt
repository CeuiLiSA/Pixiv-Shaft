package ceui.pixiv.download.maintenance

import android.app.Application
import android.net.Uri
import androidx.room.Room
import ceui.lisa.activities.Shaft
import ceui.lisa.database.AppDatabase
import ceui.lisa.database.DownloadEntity
import ceui.lisa.utils.Params
import ceui.lisa.utils.Settings
import ceui.loxia.ImageUrls
import ceui.loxia.Novel
import ceui.loxia.Series
import ceui.loxia.User
import ceui.pixiv.api.model.Illust
import ceui.pixiv.api.model.MetaPage
import ceui.pixiv.api.model.MetaSinglePage
import ceui.pixiv.download.backend.StorageBackend
import ceui.pixiv.download.config.BucketConfig
import ceui.pixiv.download.config.ConfigPresets
import ceui.pixiv.download.config.DownloadConfig
import ceui.pixiv.download.config.StorageChoice
import ceui.pixiv.download.model.Bucket
import ceui.pixiv.download.model.DownloadRecordSlim
import ceui.pixiv.download.model.RelativePath
import ceui.pixiv.ui.bulk.FetchEvent
import com.google.gson.Gson
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class RenameSweeperMigrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var app: Application
    private lateinit var db: AppDatabase
    private lateinit var storageRoot: File
    private lateinit var docsDir: File
    private var prevGson: Gson? = null
    private var prevSettings: Settings? = null

    private val imagesStorage = StorageChoice.MediaStore(StorageChoice.MediaStore.Collection.Images)
    private val downloadsStorage = StorageChoice.MediaStore(StorageChoice.MediaStore.Collection.Downloads)

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        prevGson = Shaft.sGson
        prevSettings = Shaft.sSettings
        Shaft.sGson = Gson()
        Shaft.sSettings = Settings()
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        storageRoot = tempFolder.newFolder("storage")
        docsDir = File(storageRoot, "Documents").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        db.close()
        Shaft.sGson = prevGson
        Shaft.sSettings = prevSettings
    }

    private fun testIllust(
        id: Long,
        title: String,
        authorId: Long,
        authorName: String,
        pageCount: Int = 1,
    ): Illust = Illust(
        id = id,
        title = title,
        type = "illust",
        page_count = pageCount,
        create_date = "2026-05-01T12:00:00+09:00",
        width = 1200,
        height = 1600,
        x_restrict = 0,
        illust_ai_type = 1,
        user = User(id = authorId, name = authorName),
        image_urls = ImageUrls(large = "https://i.pximg.net/img-master/img/${id}_p0.jpg"),
        meta_single_page = if (pageCount == 1) {
            MetaSinglePage(original_image_url = "https://i.pximg.net/img-original/img/${id}_p0.jpg")
        } else {
            null
        },
        meta_pages = if (pageCount > 1) {
            (0 until pageCount).map { p ->
                MetaPage(image_urls = ImageUrls(original = "https://i.pximg.net/img-original/img/${id}_p$p.jpg"))
            }
        } else {
            emptyList()
        },
        visible = true,
    )

    private fun testNovel(
        id: Long,
        title: String,
        authorId: Long,
        authorName: String,
        seriesTitle: String? = null,
    ): Novel = Novel(
        id = id,
        title = title,
        user = User(id = authorId, name = authorName),
        create_date = "2026-05-01T12:00:00+09:00",
        x_restrict = 0,
        series = seriesTitle?.let { Series(id = 77L, title = it) },
    )

    private fun writeFile(relativePath: String, content: ByteArray): File {
        val f = File(storageRoot, relativePath)
        f.parentFile?.mkdirs()
        f.writeBytes(content)
        return f
    }

    private fun localBackend(rootDir: File): StorageBackend = object : StorageBackend {
        override val isContentScheme: Boolean = false

        private fun fileFor(relPath: RelativePath): File {
            val dir = relPath.directory.fold(rootDir) { acc, seg -> File(acc, seg) }
            return File(dir, relPath.filename)
        }

        override fun open(relPath: RelativePath, mime: String): StorageBackend.WriteHandle {
            val target = fileFor(relPath)
            target.parentFile?.mkdirs()
            val stream = FileOutputStream(target)
            return StorageBackend.WriteHandle(
                uri = Uri.fromFile(target),
                stream = stream,
                onFinish = {},
                onAbort = { target.delete() },
            )
        }

        override fun exists(relPath: RelativePath): Boolean = fileFor(relPath).exists()

        override fun findExistingUri(relPath: RelativePath): Uri? =
            fileFor(relPath).takeIf { it.isFile }?.let(Uri::fromFile)

        override fun delete(relPath: RelativePath): Boolean = fileFor(relPath).delete()
    }

    private fun backendForChoice(safRoot: File? = null): (android.content.Context, StorageChoice) -> StorageBackend =
        { _, choice ->
            when (choice) {
                is StorageChoice.MediaStore -> {
                    val dirName = DownloadMigrationPathRules.collectionRoot(choice.collection)
                    localBackend(File(storageRoot, dirName))
                }
                is StorageChoice.Saf -> localBackend(requireNotNull(safRoot))
                StorageChoice.AppCache -> localBackend(File(storageRoot, "cache"))
            }
        }

    @Test
    fun `organizes flat files into author and multi-page subfolders, cleans empty dirs, and stays idempotent`() =
        runBlocking {
            val dao = db.downloadDao()
            val multiIllust = testIllust(1001L, "Sunset", 42L, "Alice", pageCount = 2)
            val singleIllust = testIllust(1002L, "Solo", 42L, "Alice", pageCount = 1)

            val p0Bytes = "image-p0-bytes".toByteArray()
            val p1Bytes = "image-p1-bytes".toByteArray()
            val soloBytes = "image-solo-bytes".toByteArray()

            val f0 = writeFile("Pictures/ShaftImages/Sunset_1001_p0.jpg", p0Bytes)
            val f1 = writeFile("Pictures/ShaftImages/Sunset_1001_p1.jpg", p1Bytes)
            val fSolo = writeFile("Pictures/ShaftImages/Solo_1002_p0.jpg", soloBytes)

            listOf(
                Triple(f0, multiIllust, 0),
                Triple(f1, multiIllust, 1),
                Triple(fSolo, singleIllust, 0),
            ).forEachIndexed { idx, (file, illust, page) ->
                dao.insertDownload(
                    DownloadEntity().apply {
                        fileName = file.name
                        filePath = Uri.fromFile(file).toString()
                        illustId = illust.id
                        this.page = page
                        downloadTime = 1000L + idx
                        illustGson = DownloadRecordSlim.createIllustJson(illust)
                    },
                )
            }

            // 切换到「按作者分组（多P建子文件夹）」+ 页码补零
            val targetConfig = ConfigPresets.byAuthorMultiPageGroup(imagesStorage, downloadsStorage)
                .copy(pageIndexFrom1 = true, padPageNumber = true)

            val plan = RenameSweeper.plan(
                context = app,
                dao = dao,
                config = targetConfig,
                backendFactory = backendForChoice(),
                storageWritableCheck = { _, _, _ -> true },
                externalStorageRoot = storageRoot.absolutePath,
                documentsDir = docsDir.absolutePath,
                sdkInt = 28,
            )

            assertEquals(3, plan.totalRows)
            assertEquals(3, plan.entries.size)
            assertEquals(3, plan.moveCount)
            assertEquals(0, plan.alreadyMatching)

            val events = RenameSweeper.commit(
                context = app,
                dao = dao,
                plan = plan,
                backendFactory = backendForChoice(),
                externalStorageRoot = storageRoot.absolutePath,
                documentsDir = docsDir.absolutePath,
                sdkInt = 28,
            ).toList()

            val done = events.filterIsInstance<FetchEvent.Done>().single()
            assertEquals(3, done.total)

            // 验证磁盘新路径和内容（padPageNumber = true，宽度下限 2 → p01 / p02）
            val movedP0 = File(storageRoot, "Pictures/Shaft/Alice (42)/Sunset 1001/Sunset 1001 p01.jpg")
            val movedP1 = File(storageRoot, "Pictures/Shaft/Alice (42)/Sunset 1001/Sunset 1001 p02.jpg")
            val movedSolo = File(storageRoot, "Pictures/Shaft/Alice (42)/Solo 1002.jpg")
            assertTrue(movedP0.isFile)
            assertTrue(movedP1.isFile)
            assertTrue(movedSolo.isFile)
            assertArrayEquals(p0Bytes, movedP0.readBytes())
            assertArrayEquals(p1Bytes, movedP1.readBytes())
            assertArrayEquals(soloBytes, movedSolo.readBytes())

            // 原文件已被移走，搬空的 ShaftImages 子目录也已清理，但 Pictures 根目录保留
            assertFalse(f0.exists())
            assertFalse(File(storageRoot, "Pictures/ShaftImages").exists())
            assertTrue(File(storageRoot, "Pictures").isDirectory)

            // DB 记录已同步到新文件名与新 filePath
            val row0 = dao.getDownloadByFileName(movedP0.name)
            assertNotNull(row0)
            assertEquals(Uri.fromFile(movedP0).toString(), row0.filePath)
            assertEquals("illust:1001", row0.cardKey)
            assertNull(dao.getDownloadByFileName("Sunset_1001_p0.jpg"))

            // 幂等性：再次扫描应全部已符合当前设置，0 待处理项
            val secondPlan = RenameSweeper.plan(
                context = app,
                dao = dao,
                config = targetConfig,
                backendFactory = backendForChoice(),
                storageWritableCheck = { _, _, _ -> true },
                externalStorageRoot = storageRoot.absolutePath,
                documentsDir = docsDir.absolutePath,
                sdkInt = 28,
            )
            assertEquals(3, secondPlan.alreadyMatching)
            assertTrue(secondPlan.entries.isEmpty())
        }

    @Test
    fun `migrates files across storage locations even when filename stays unchanged`() = runBlocking {
        val dao = db.downloadDao()
        val illust = testIllust(2001L, "Star", 9L, "Bob", pageCount = 1)
        val payload = "star-image-content".toByteArray()
        val oldFile = writeFile("Pictures/Shaft/Bob (9)/Star 2001.jpg", payload)

        dao.insertDownload(
            DownloadEntity().apply {
                fileName = oldFile.name
                filePath = Uri.fromFile(oldFile).toString()
                illustId = illust.id
                page = 0
                downloadTime = 2000L
                illustGson = DownloadRecordSlim.createIllustJson(illust)
            },
        )

        // 文件名和目录模板不变，但存储位置从 Pictures 改为 Downloads
        val targetConfig = ConfigPresets.byAuthor(downloadsStorage, downloadsStorage)
        val plan = RenameSweeper.plan(
            context = app,
            dao = dao,
            config = targetConfig,
            backendFactory = backendForChoice(),
            storageWritableCheck = { _, _, _ -> true },
            externalStorageRoot = storageRoot.absolutePath,
            documentsDir = docsDir.absolutePath,
            sdkInt = 28,
        )

        assertEquals(1, plan.entries.size)
        assertEquals("Star 2001.jpg", plan.entries.single().oldFileName)
        assertEquals("Star 2001.jpg", plan.entries.single().newFileName)

        val events = RenameSweeper.commit(
            context = app,
            dao = dao,
            plan = plan,
            backendFactory = backendForChoice(),
            externalStorageRoot = storageRoot.absolutePath,
            documentsDir = docsDir.absolutePath,
            sdkInt = 28,
        ).toList()

        assertEquals(1, events.filterIsInstance<FetchEvent.Done>().single().total)
        val migrated = File(storageRoot, "Download/Shaft/Bob (9)/Star 2001.jpg")
        assertTrue(migrated.isFile)
        assertArrayEquals(payload, migrated.readBytes())
        assertFalse(oldFile.exists())

        val updatedRow = dao.getDownloadByFileName("Star 2001.jpg")
        assertNotNull(updatedRow)
        assertEquals(Uri.fromFile(migrated).toString(), updatedRow.filePath)
    }

    @Test
    fun `migrates cross-storage to custom SAF target via copy-verify-delete and updates DB`() = runBlocking {
        val dao = db.downloadDao()
        val illust = testIllust(3001L, "Ocean", 88L, "Carol", pageCount = 1)
        val payload = ByteArray(128 * 1024) { (it % 251).toByte() }
        val oldFile = writeFile("Pictures/ShaftImages/Ocean_3001.png", payload)

        dao.insertDownload(
            DownloadEntity().apply {
                fileName = oldFile.name
                filePath = Uri.fromFile(oldFile).toString()
                illustId = illust.id
                page = 0
                downloadTime = 3000L
                illustGson = DownloadRecordSlim.createIllustJson(illust)
            },
        )

        val safDir = tempFolder.newFolder("custom_saf_root")
        val safUri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ACustomSaf")
        val safStorage = StorageChoice.Saf(safUri)
        val targetConfig = ConfigPresets.byAuthor(safStorage, safStorage)

        val plan = RenameSweeper.plan(
            context = app,
            dao = dao,
            config = targetConfig,
            backendFactory = backendForChoice(safRoot = safDir),
            storageWritableCheck = { _, _, _ -> true },
            externalStorageRoot = storageRoot.absolutePath,
            documentsDir = docsDir.absolutePath,
            sdkInt = 34,
        )

        assertEquals(1, plan.entries.size)
        assertEquals(DownloadMigrationPathRules.ActionKind.MIGRATE_CROSS_STORAGE, plan.entries.single().actionKind)

        val events = RenameSweeper.commit(
            context = app,
            dao = dao,
            plan = plan,
            backendFactory = backendForChoice(safRoot = safDir),
            externalStorageRoot = storageRoot.absolutePath,
            documentsDir = docsDir.absolutePath,
            sdkInt = 34,
        ).toList()

        assertEquals(1, events.filterIsInstance<FetchEvent.Done>().single().total)
        val moved = File(safDir, "Shaft/Carol (88)/Ocean 3001.png")
        assertTrue(moved.isFile)
        assertArrayEquals(payload, moved.readBytes())
        assertFalse(oldFile.exists())

        val updated = dao.getDownloadByFileName("Ocean 3001.png")
        assertNotNull(updated)
        assertEquals(Uri.fromFile(moved).toString(), updated.filePath)
    }

    @Test
    fun `organizes recorded novel while preserving NOVEL_KEY primary key and skips series novel when template uses series_order`() =
        runBlocking {
            val dao = db.downloadDao()
            val standalone = testNovel(5001L, "Moonlight", 7L, "WriterA", seriesTitle = null)
            val inSeries = testNovel(5002L, "ChapterTwo", 7L, "WriterA", seriesTitle = "Saga")

            val f1 = writeFile("Download/ShaftNovels/old_5001.epub", "epub-data".toByteArray())
            val f2 = writeFile("Download/ShaftNovels/02_ChapterTwo.txt", "txt-data".toByteArray())

            dao.insertDownload(
                DownloadEntity().apply {
                    fileName = Params.NOVEL_KEY + standalone.id
                    filePath = Uri.fromFile(f1).toString()
                    downloadTime = 5001L
                    illustGson = DownloadRecordSlim.createNovelJson(standalone)
                },
            )
            dao.insertDownload(
                DownloadEntity().apply {
                    fileName = Params.NOVEL_KEY + inSeries.id
                    filePath = Uri.fromFile(f2).toString()
                    downloadTime = 5002L
                    illustGson = DownloadRecordSlim.createNovelJson(inSeries)
                },
            )

            // BySeries 预设小说模板含 {series_order}：独立小说正常迁移，系列小说安全跳过
            val seriesConfig = ConfigPresets.bySeries(imagesStorage, downloadsStorage)
            val plan = RenameSweeper.plan(
                context = app,
                dao = dao,
                config = seriesConfig,
                backendFactory = backendForChoice(),
                storageWritableCheck = { _, _, _ -> true },
                externalStorageRoot = storageRoot.absolutePath,
                documentsDir = docsDir.absolutePath,
                sdkInt = 28,
            )

            assertEquals(1, plan.entries.size)
            assertEquals(1, plan.unknownSeriesOrder)
            assertTrue(plan.entries.single().isNovelRecord)
            assertEquals(Params.NOVEL_KEY + standalone.id, plan.entries.single().targetDbFileName)

            RenameSweeper.commit(
                context = app,
                dao = dao,
                plan = plan,
                backendFactory = backendForChoice(),
                externalStorageRoot = storageRoot.absolutePath,
                documentsDir = docsDir.absolutePath,
                sdkInt = 28,
            ).toList()

            val movedNovel = File(storageRoot, "Download/Shaft/Novels/Moonlight 5001.epub")
            assertTrue(movedNovel.isFile)
            assertFalse(f1.exists())
            // 系列小说原封不动
            assertTrue(f2.isFile)

            // 小说记录主键必须仍是 NOVEL_KEY + id，仅 filePath 更新
            val novelRow = dao.getDownloadByFileName(Params.NOVEL_KEY + standalone.id)
            assertNotNull(novelRow)
            assertEquals(Uri.fromFile(movedNovel).toString(), novelRow.filePath)
            assertEquals("novel:${Params.NOVEL_KEY}${standalone.id}", novelRow.cardKey)
        }

    @Test
    fun `skips conflicts and unwritable targets without modifying existing files`() = runBlocking {
        val dao = db.downloadDao()
        val illust = testIllust(6001L, "Conflict", 10L, "Dan", pageCount = 1)
        val srcFile = writeFile("Pictures/ShaftImages/old_6001.jpg", "source".toByteArray())
        val existingTarget = writeFile("Pictures/Shaft/Dan (10)/Conflict 6001.jpg", "existing-precious".toByteArray())

        dao.insertDownload(
            DownloadEntity().apply {
                fileName = srcFile.name
                filePath = Uri.fromFile(srcFile).toString()
                illustId = illust.id
                page = 0
                downloadTime = 6001L
                illustGson = DownloadRecordSlim.createIllustJson(illust)
            },
        )

        val byAuthorConfig = ConfigPresets.byAuthor(imagesStorage, downloadsStorage)
        val conflictPlan = RenameSweeper.plan(
            context = app,
            dao = dao,
            config = byAuthorConfig,
            backendFactory = backendForChoice(),
            storageWritableCheck = { _, _, _ -> true },
            externalStorageRoot = storageRoot.absolutePath,
            documentsDir = docsDir.absolutePath,
            sdkInt = 28,
        )
        assertEquals(0, conflictPlan.entries.size)
        assertEquals(1, conflictPlan.nameConflicts)
        assertEquals("existing-precious", existingTarget.readText())
        assertTrue(srcFile.isFile)

        // 目标目录不可写时记入 targetUnwritable
        val unwritableConfig = DownloadConfig(
            defaults = byAuthorConfig.defaults,
            perBucket = mapOf(Bucket.Illust to BucketConfig(template = "Shaft/Other/{id}.{ext}")),
        )
        val unwritablePlan = RenameSweeper.plan(
            context = app,
            dao = dao,
            config = unwritableConfig,
            backendFactory = backendForChoice(),
            storageWritableCheck = { _, _, _ -> false },
            externalStorageRoot = storageRoot.absolutePath,
            documentsDir = docsDir.absolutePath,
            sdkInt = 28,
        )
        assertEquals(0, unwritablePlan.entries.size)
        assertEquals(1, unwritablePlan.targetUnwritable)
    }
}
