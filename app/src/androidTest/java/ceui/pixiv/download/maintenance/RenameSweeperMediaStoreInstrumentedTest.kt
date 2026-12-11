package ceui.pixiv.download.maintenance

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.widget.NestedScrollView
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.database.AppDatabase
import ceui.lisa.database.DownloadEntity
import ceui.lisa.utils.Params
import ceui.loxia.ImageUrls
import ceui.loxia.Novel
import ceui.loxia.User
import ceui.pixiv.api.model.Illust
import ceui.pixiv.api.model.MetaPage
import ceui.pixiv.api.model.MetaSinglePage
import ceui.pixiv.download.DownloadsRegistry
import ceui.pixiv.download.RecordedPageProbe
import ceui.pixiv.download.backend.MediaStoreBackend
import ceui.pixiv.download.config.BucketConfig
import ceui.pixiv.download.config.BucketDefaults
import ceui.pixiv.download.config.DownloadConfig
import ceui.pixiv.download.config.StorageChoice
import ceui.pixiv.download.maintenance.DownloadMigrationPathRules.ActionKind
import ceui.pixiv.download.model.Bucket
import ceui.pixiv.download.model.DownloadRecordSlim
import ceui.pixiv.download.model.RelativePath
import ceui.pixiv.ui.bulk.FetchEvent
import ceui.pixiv.ui.navigation.TemplateRoute
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 真机 Scoped Storage / MediaStore 端到端验证（issue #1363）：
 * 验证同集合移动目录+改名、Pictures ↔ Downloads 跨集合迁移、MP4 动图 Video 表迁移与整理、
 * 已记录小说整理与主键保留，全部操作均在隔离的临时目录前缀下执行并在 tearDown 彻底清理。
 */
@RunWith(AndroidJUnit4::class)
class RenameSweeperMediaStoreInstrumentedTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var runTag: String
    private val createdUris = LinkedHashSet<Uri>()

    private val imagesStorage = StorageChoice.MediaStore(StorageChoice.MediaStore.Collection.Images)
    private val downloadsStorage = StorageChoice.MediaStore(StorageChoice.MediaStore.Collection.Downloads)

    @Before
    fun setUp() {
        assumeTrue("Scoped Storage MediaStore tests require API 29+", Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        context = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        runTag = "ShaftMigTest_${UUID.randomUUID().toString().take(8)}"
    }

    @After
    fun tearDown() {
        val dao = db.downloadDao()
        runCatching {
            dao.getAll(500, 0).forEach { row ->
                runCatching { Uri.parse(row.filePath) }.getOrNull()?.let { createdUris.add(it) }
            }
        }
        createdUris.forEach { uri ->
            runCatching { context.contentResolver.delete(uri, null, null) }
        }
        createdUris.clear()
        db.close()
    }

    @Test
    fun mediaStore_sameCollection_movesIntoAuthorAndMultiPageSubfolder_andSyncsDb() = runBlocking {
        val dao = db.downloadDao()
        val illust = sampleIllust(id = 99001L, title = "Sunset", authorId = 42L, authorName = "Alice", pageCount = 2)
        val jpeg0 = tinyJpegBytes(0x11)
        val jpeg1 = tinyJpegBytes(0x22)

        val imagesBackend = MediaStoreBackend(context, StorageChoice.MediaStore.Collection.Images)
        val uri0 = writeViaBackend(imagesBackend, RelativePath(listOf(runTag, "Flat", "old_99001_p0.jpg")), "image/jpeg", jpeg0)
        val uri1 = writeViaBackend(imagesBackend, RelativePath(listOf(runTag, "Flat", "old_99001_p1.jpg")), "image/jpeg", jpeg1)

        insertIllustRow(dao, illust, page = 0, fileName = "old_99001_p0.jpg", uri = uri0, time = 1001L)
        insertIllustRow(dao, illust, page = 1, fileName = "old_99001_p1.jpg", uri = uri1, time = 1002L)

        val targetConfig = DownloadConfig(
            defaults = BucketDefaults(
                template = "$runTag/{author} ({author_id})/[?p>1:{title} {id}/]{title} {id}[?p>1: p{page}].{ext}",
                storage = imagesStorage,
            ),
            pageIndexFrom1 = true,
            padPageNumber = true,
        )

        val plan = RenameSweeper.plan(context, dao, targetConfig)
        assertEquals(2, plan.entries.size)
        assertTrue(plan.entries.all { it.actionKind == ActionKind.MOVE_IN_PLACE })

        val events = RenameSweeper.commit(context, dao, plan).toList()
        assertEquals(2, events.filterIsInstance<FetchEvent.Done>().single().total)

        val row0 = dao.getDownloadByFileName("Sunset 99001 p01.jpg")
        val row1 = dao.getDownloadByFileName("Sunset 99001 p02.jpg")
        assertNotNull(row0)
        assertNotNull(row1)
        assertNull(dao.getDownloadByFileName("old_99001_p0.jpg"))
        assertNull(dao.getDownloadByFileName("old_99001_p1.jpg"))

        val movedUri0 = Uri.parse(row0.filePath)
        val movedUri1 = Uri.parse(row1.filePath)
        createdUris.add(movedUri0)
        createdUris.add(movedUri1)

        val loc0 = RenameSweeper.inspectCurrentLocation(context, row0.filePath)
        assertEquals("Sunset 99001 p01.jpg", loc0.displayName)
        assertTrue(
            "Expected Pictures/$runTag/Alice (42)/Sunset 99001/, got ${loc0.mediaStoreRelativePath}",
            DownloadMigrationPathRules.relativePathsEqual(
                loc0.mediaStoreRelativePath.orEmpty(),
                "Pictures/$runTag/Alice (42)/Sunset 99001/",
            ),
        )
        assertArrayEquals(jpeg0, readBytes(movedUri0))
        assertArrayEquals(jpeg1, readBytes(movedUri1))

        // 幂等校验
        val secondPlan = RenameSweeper.plan(context, dao, targetConfig)
        assertEquals(2, secondPlan.alreadyMatching)
        assertTrue(secondPlan.entries.isEmpty())
    }

    @Test
    fun mediaStore_crossCollection_migratesPicturesToDownloadsAndBack_andUpdatesDb() = runBlocking {
        val dao = db.downloadDao()
        val illust = sampleIllust(id = 99002L, title = "Ocean", authorId = 88L, authorName = "Bob", pageCount = 1)
        val jpeg = tinyJpegBytes(0x33)

        val imagesBackend = MediaStoreBackend(context, StorageChoice.MediaStore.Collection.Images)
        val startUri = writeViaBackend(
            imagesBackend,
            RelativePath(listOf(runTag, "Bob (88)", "Ocean 99002.jpg")),
            "image/jpeg",
            jpeg,
        )
        insertIllustRow(dao, illust, page = 0, fileName = "Ocean 99002.jpg", uri = startUri, time = 2001L)

        // 1) Pictures -> Downloads（同名不改名，纯换存储位置）
        val toDownloadsConfig = DownloadConfig(
            defaults = BucketDefaults(
                template = "$runTag/{author} ({author_id})/{title} {id}.{ext}",
                storage = downloadsStorage,
            ),
        )
        val planToDownloads = RenameSweeper.plan(context, dao, toDownloadsConfig)
        assertEquals(1, planToDownloads.entries.size)
        assertEquals(ActionKind.MIGRATE_CROSS_STORAGE, planToDownloads.entries.single().actionKind)

        val events1 = RenameSweeper.commit(context, dao, planToDownloads).toList()
        assertEquals(1, events1.filterIsInstance<FetchEvent.Done>().single().total)

        val rowInDownloads = dao.getDownloadByFileName("Ocean 99002.jpg")
        assertNotNull(rowInDownloads)
        val dlUri = Uri.parse(rowInDownloads.filePath)
        createdUris.add(dlUri)
        assertNotEquals(startUri.toString(), dlUri.toString())
        assertNull("Old Pictures file should be deleted after cross-storage migration", RecordedPageProbe.usableUri(context, startUri))
        assertArrayEquals(jpeg, readBytes(dlUri))
        val dlLoc = RenameSweeper.inspectCurrentLocation(context, rowInDownloads.filePath)
        assertTrue(
            "Expected Download/$runTag/Bob (88)/, got ${dlLoc.mediaStoreRelativePath}",
            DownloadMigrationPathRules.relativePathsEqual(
                dlLoc.mediaStoreRelativePath.orEmpty(),
                "Download/$runTag/Bob (88)/",
            ),
        )

        // 2) Downloads -> Pictures（反向迁回，同时换子目录）
        val backToPicturesConfig = DownloadConfig(
            defaults = BucketDefaults(
                template = "$runTag/Back/{author} ({author_id})/{title} {id}.{ext}",
                storage = imagesStorage,
            ),
        )
        val planBack = RenameSweeper.plan(context, dao, backToPicturesConfig)
        assertEquals(1, planBack.entries.size)
        assertEquals(ActionKind.MIGRATE_CROSS_STORAGE, planBack.entries.single().actionKind)

        val events2 = RenameSweeper.commit(context, dao, planBack).toList()
        assertEquals(1, events2.filterIsInstance<FetchEvent.Done>().single().total)

        val rowBack = dao.getDownloadByFileName("Ocean 99002.jpg")
        assertNotNull(rowBack)
        val picUri = Uri.parse(rowBack.filePath)
        createdUris.add(picUri)
        assertNull("Old Downloads file should be deleted after moving back", RecordedPageProbe.usableUri(context, dlUri))
        assertArrayEquals(jpeg, readBytes(picUri))
        val picLoc = RenameSweeper.inspectCurrentLocation(context, rowBack.filePath)
        assertTrue(
            "Expected Pictures/$runTag/Back/Bob (88)/, got ${picLoc.mediaStoreRelativePath}",
            DownloadMigrationPathRules.relativePathsEqual(
                picLoc.mediaStoreRelativePath.orEmpty(),
                "Pictures/$runTag/Back/Bob (88)/",
            ),
        )
    }

    @Test
    fun mediaStore_ugoiraMp4_crossMigratesToPicturesVideoTable_andMovesInPlace() = runBlocking {
        val dao = db.downloadDao()
        val ugoira = sampleUgoira(id = 99003L, title = "Spin", authorId = 77L, authorName = "Carol")
        val mp4 = tinyMp4Bytes()

        val dlBackend = MediaStoreBackend(context, StorageChoice.MediaStore.Collection.Downloads)
        val startUri = writeViaBackend(
            dlBackend,
            RelativePath(listOf(runTag, "Spin_99003.mp4")),
            "video/mp4",
            mp4,
        )
        insertIllustRow(dao, ugoira, page = 0, fileName = "Spin_99003.mp4", uri = startUri, time = 3001L)

        // 1) Downloads -> Pictures（自动落入 Video 表）
        val toPictures = DownloadConfig(
            defaults = BucketDefaults(template = "$runTag/{title} {id}.{ext}", storage = imagesStorage),
            perBucket = mapOf(
                Bucket.Ugoira to BucketConfig(
                    template = "$runTag/Ugoira/{title} {id}.gif",
                    storage = imagesStorage,
                ),
            ),
        )
        val plan1 = RenameSweeper.plan(context, dao, toPictures)
        assertEquals(1, plan1.entries.size)
        assertEquals(ActionKind.MIGRATE_CROSS_STORAGE, plan1.entries.single().actionKind)
        assertEquals("Spin 99003.mp4", plan1.entries.single().newFileName)

        val events1 = RenameSweeper.commit(context, dao, plan1).toList()
        assertEquals(1, events1.filterIsInstance<FetchEvent.Done>().single().total)

        val rowInPic = dao.getDownloadByFileName("Spin 99003.mp4")
        assertNotNull(rowInPic)
        val videoUri = Uri.parse(rowInPic.filePath)
        createdUris.add(videoUri)
        assertNull(RecordedPageProbe.usableUri(context, startUri))
        assertArrayEquals(mp4, readBytes(videoUri))

        // 2) Pictures 内再按作者分组整理（Video 表原地移动）
        val byAuthorPic = DownloadConfig(
            defaults = BucketDefaults(template = "$runTag/{title} {id}.{ext}", storage = imagesStorage),
            perBucket = mapOf(
                Bucket.Ugoira to BucketConfig(
                    template = "$runTag/Ugoira/{author} ({author_id})/{title} {id}.gif",
                    storage = imagesStorage,
                ),
            ),
        )
        val plan2 = RenameSweeper.plan(context, dao, byAuthorPic)
        assertEquals(1, plan2.entries.size)
        assertEquals(ActionKind.MOVE_IN_PLACE, plan2.entries.single().actionKind)

        val events2 = RenameSweeper.commit(context, dao, plan2).toList()
        assertEquals(1, events2.filterIsInstance<FetchEvent.Done>().single().total)

        val movedRow = dao.getDownloadByFileName("Spin 99003.mp4")
        assertNotNull(movedRow)
        val loc2 = RenameSweeper.inspectCurrentLocation(context, movedRow.filePath)
        assertTrue(
            "Expected Pictures/$runTag/Ugoira/Carol (77)/, got ${loc2.mediaStoreRelativePath}",
            DownloadMigrationPathRules.relativePathsEqual(
                loc2.mediaStoreRelativePath.orEmpty(),
                "Pictures/$runTag/Ugoira/Carol (77)/",
            ),
        )
    }

    @Test
    fun mediaStore_recordedNovel_movesFolder_andPreservesNovelKeyPrimaryKey() = runBlocking {
        val dao = db.downloadDao()
        val novel = Novel(
            id = 99004L,
            title = "Starlight",
            user = User(id = 66L, name = "WriterD"),
            create_date = "2026-05-01T12:00:00+09:00",
            x_restrict = 0,
        )
        val textBytes = "Chapter 1: Hello Pixel 8".toByteArray(Charsets.UTF_8)
        val dlBackend = MediaStoreBackend(context, StorageChoice.MediaStore.Collection.Downloads)
        val startUri = writeViaBackend(
            dlBackend,
            RelativePath(listOf(runTag, "OldNovels", "old_novel.txt")),
            "text/plain",
            textBytes,
        )

        val novelPk = Params.NOVEL_KEY + novel.id
        dao.insertDownload(
            DownloadEntity().apply {
                fileName = novelPk
                filePath = startUri.toString()
                downloadTime = 4001L
                illustGson = DownloadRecordSlim.createNovelJson(novel)
            },
        )

        val novelConfig = DownloadConfig(
            defaults = BucketDefaults(template = "$runTag/{title} {id}.{ext}", storage = imagesStorage),
            perBucket = mapOf(
                Bucket.Novel to BucketConfig(
                    template = "$runTag/Novels/{author} ({author_id})/{title} {id}.txt",
                    storage = downloadsStorage,
                ),
            ),
        )

        val plan = RenameSweeper.plan(context, dao, novelConfig)
        assertEquals(1, plan.entries.size)
        assertTrue(plan.entries.single().isNovelRecord)
        assertEquals(ActionKind.MOVE_IN_PLACE, plan.entries.single().actionKind)

        val events = RenameSweeper.commit(context, dao, plan).toList()
        assertEquals(1, events.filterIsInstance<FetchEvent.Done>().single().total)

        val updated = dao.getDownloadByFileName(novelPk)
        assertNotNull("Novel primary key must stay NOVEL_KEY+id", updated)
        assertEquals("novel:$novelPk", updated.cardKey)
        val movedUri = Uri.parse(updated.filePath)
        createdUris.add(movedUri)
        assertArrayEquals(textBytes, readBytes(movedUri))
        val loc = RenameSweeper.inspectCurrentLocation(context, updated.filePath)
        assertEquals("Starlight 99004.txt", loc.displayName)
        assertTrue(
            "Expected Download/$runTag/Novels/WriterD (66)/, got ${loc.mediaStoreRelativePath}",
            DownloadMigrationPathRules.relativePathsEqual(
                loc.mediaStoreRelativePath.orEmpty(),
                "Download/$runTag/Novels/WriterD (66)/",
            ),
        )
    }

    @Test
    fun settingsUi_storageAndRuleChangePrompts_executeRealMediaStoreMigrationEndToEnd() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val realDao = AppDatabase.getAppDatabase(context).downloadDao()
        assumeTrue(
            "Skip real-AppDatabase UI migration test when device already has existing download records",
            realDao.getAll(1, 0).isEmpty(),
        )
        val originalConfig = DownloadsRegistry.store.loadOrFallback()
        val illust = sampleIllust(
            id = 99100L,
            title = "UiSunset",
            authorId = 55L,
            authorName = "UiAuthor",
            pageCount = 1,
        )
        val jpeg = tinyJpegBytes(0x7A)
        val oldFileName = "ui_old_${runTag}_99100.jpg"
        val imagesBackend = MediaStoreBackend(context, StorageChoice.MediaStore.Collection.Images)
        val startUri = writeViaBackend(
            imagesBackend,
            RelativePath(listOf(runTag, "OldFlat", oldFileName)),
            "image/jpeg",
            jpeg,
        )

        try {
            DownloadsRegistry.store.save(
                DownloadConfig(
                    defaults = BucketDefaults(
                        template = "$runTag/{author} ({author_id})/{title} {id}.{ext}",
                        storage = imagesStorage,
                    ),
                    perBucket = mapOf(
                        Bucket.Illust to BucketConfig(
                            template = "$runTag/{author} ({author_id})/{title} {id}.{ext}",
                            storage = imagesStorage,
                        ),
                    ),
                    pageIndexFrom1 = true,
                    padPageNumber = false,
                ),
            )
            DownloadsRegistry.invalidateBackends()
            insertIllustRow(realDao, illust, page = 0, fileName = oldFileName, uri = startUri, time = 9_999_999_999_000L)

            // 1) 打开「管理存储位置」页：核对常驻迁移卡片、切换 Illust 存储位置到 Downloads、按返回弹出迁移追问并走完扫描→预览→执行
            val storageIntent = Intent(context, TemplateActivity::class.java)
                .putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.MANAGE_STORAGE_SETTINGS.key)
            ActivityScenario.launch<TemplateActivity>(storageIntent).use { scenario ->
                scenario.onActivity { activity ->
                    val scroll = activity.findViewById<NestedScrollView>(R.id.scroll_view)
                    scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
                    val container = activity.findViewById<ViewGroup>(R.id.bucket_container)
                    val illustCard = container.getChildAt(0)
                    illustCard.findViewById<View>(R.id.pill_downloads).performClick()
                    activity.onBackPressedDispatcher.onBackPressed()
                }

                val storagePromptText = context.getString(R.string.rename_dl_prompt_after_storage)
                assertTrue(
                    "Storage change prompt should appear",
                    awaitWindowText(storagePromptText.substringBefore("\n"), timeoutMs = 5_000),
                )

                assertTrue(
                    "Should click go button on storage change prompt",
                    clickWindowText(context.getString(R.string.rename_dl_go)),
                )

                assertTrue(
                    "Preview dialog should appear after scan",
                    awaitWindowText(context.getString(R.string.rename_dl_preview_title), timeoutMs = 15_000),
                )

                assertTrue(
                    "Should click confirm button on preview dialog",
                    clickWindowText(context.getString(R.string.rename_dl_confirm)),
                )

                assertTrue(
                    "FetchProgressDialog should reach completed state",
                    awaitWindowText(context.getString(R.string.rename_dl_progress_done_title), timeoutMs = 20_000),
                )
            }

            // 验证真实 AppDatabase 与真实 MediaStore.Downloads 已同步迁移完毕
            val migratedRow = realDao.getDownloadByFileName("UiSunset 99100.jpg")
            assertNotNull("Expected migrated row in real AppDatabase", migratedRow)
            val migratedUri = Uri.parse(migratedRow.filePath)
            createdUris.add(migratedUri)
            assertNotEquals(startUri.toString(), migratedUri.toString())
            assertNull(
                "Original Pictures file should be removed after UI migration",
                RecordedPageProbe.usableUri(context, startUri),
            )
            assertArrayEquals(jpeg, readBytes(migratedUri))
            val loc = RenameSweeper.inspectCurrentLocation(context, migratedRow.filePath)
            assertTrue(
                "Expected Download/$runTag/UiAuthor (55)/, got ${loc.mediaStoreRelativePath}",
                DownloadMigrationPathRules.relativePathsEqual(
                    loc.mediaStoreRelativePath.orEmpty(),
                    "Download/$runTag/UiAuthor (55)/",
                ),
            )

            // 2) 打开「下载路径 / 文件名」页：验证常驻卡片更新文案与页码补零开关追问弹窗
            val pathIntent = Intent(context, TemplateActivity::class.java)
                .putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.DOWNLOAD_PATH_SETTINGS.key)
            ActivityScenario.launch<TemplateActivity>(pathIntent).use { scenario ->
                scenario.onActivity { activity ->
                    val entryBtn = findTextViewByText(
                        activity.window.decorView,
                        context.getString(R.string.rename_dl_entry),
                    )
                    assertNotNull("Rename/migrate entry button should exist on DownloadPathSettings", entryBtn)
                    val scroll = findFirstScrollView(activity.window.decorView)
                    scroll?.post {
                        entryBtn?.let { scroll.scrollTo(0, (it.top - 300).coerceAtLeast(0)) }
                    }
                    val padToggle = findTextViewByText(
                        activity.window.decorView,
                        context.getString(R.string.download_path_pad_page_off),
                    ) ?: findTextViewByText(
                        activity.window.decorView,
                        context.getString(R.string.download_path_pad_page_on),
                    )
                    assertNotNull("Pad page toggle should exist", padToggle)
                    padToggle?.performClick()
                }
                val rulePromptText = context.getString(R.string.rename_dl_prompt_after_rule)
                assertTrue(
                    "Rule change prompt should appear after toggling padPageNumber",
                    awaitWindowText(rulePromptText.substringBefore("\n"), timeoutMs = 5_000),
                )
                clickWindowText(context.getString(R.string.rename_dl_later))
            }
            instrumentation.waitForIdleSync()
        } finally {
            DownloadsRegistry.store.save(originalConfig)
            DownloadsRegistry.invalidateBackends()
            runCatching {
                realDao.getDoneIllustPages(illust.id, Params.NOVEL_KEY).forEach { p ->
                    runCatching { Uri.parse(p.filePath) }.getOrNull()?.let { createdUris.add(it) }
                }
                realDao.deleteDoneIllust(illust.id, Params.NOVEL_KEY)
            }
        }
    }

    private fun awaitWindowText(snippet: String, timeoutMs: Long): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (findNodeContainingText(snippet) != null) return true
            SystemClock.sleep(200)
        }
        return false
    }

    private fun clickWindowText(exactOrPrefix: String): Boolean {
        val deadline = SystemClock.uptimeMillis() + 5_000L
        while (SystemClock.uptimeMillis() < deadline) {
            val node = findNodeContainingText(exactOrPrefix)
            if (node != null) {
                var target: AccessibilityNodeInfo? = node
                while (target != null && !target.isClickable) {
                    target = target.parent
                }
                if (target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true
                }
            }
            SystemClock.sleep(150)
        }
        return false
    }

    private fun findNodeContainingText(snippet: String): AccessibilityNodeInfo? {
        val uiAutomation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val windows = uiAutomation.windows
        for (i in windows.indices.reversed()) {
            val root = windows[i].root ?: continue
            findInTree(root, snippet)?.let { return it }
        }
        return uiAutomation.rootInActiveWindow?.let { findInTree(it, snippet) }
    }

    private fun findInTree(node: AccessibilityNodeInfo, snippet: String): AccessibilityNodeInfo? {
        val text = node.text?.toString()
        if (text != null && text.contains(snippet)) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findInTree(child, snippet)?.let { return it }
        }
        return null
    }

    private fun findTextViewByText(view: View, text: String): TextView? {
        if (view is TextView && view.text?.toString() == text) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findTextViewByText(view.getChildAt(i), text)?.let { return it }
            }
        }
        return null
    }

    private fun findFirstScrollView(view: View): ScrollView? {
        if (view is ScrollView) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findFirstScrollView(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    // ---- helpers ------------------------------------------------------------

    private fun writeViaBackend(
        backend: MediaStoreBackend,
        relPath: RelativePath,
        mime: String,
        bytes: ByteArray,
    ): Uri {
        val handle = backend.open(relPath, mime)
        try {
            handle.stream.use { it.write(bytes) }
            handle.onFinish()
        } catch (t: Throwable) {
            handle.onAbort()
            throw t
        }
        createdUris.add(handle.uri)
        return handle.uri
    }

    private fun insertIllustRow(
        dao: ceui.lisa.database.DownloadDao,
        illust: Illust,
        page: Int,
        fileName: String,
        uri: Uri,
        time: Long,
    ) {
        dao.insertDownload(
            DownloadEntity().apply {
                this.fileName = fileName
                this.filePath = uri.toString()
                this.illustId = illust.id
                this.page = page
                this.downloadTime = time
                this.illustGson = DownloadRecordSlim.createIllustJson(illust)
            },
        )
    }

    private fun readBytes(uri: Uri): ByteArray =
        context.contentResolver.openInputStream(uri)!!.use { input ->
            val out = ByteArrayOutputStream()
            input.copyTo(out)
            out.toByteArray()
        }

    private fun sampleIllust(
        id: Long,
        title: String,
        authorId: Long,
        authorName: String,
        pageCount: Int,
    ): Illust = Illust(
        id = id,
        title = title,
        type = "illust",
        page_count = pageCount,
        create_date = "2026-05-01T12:00:00+09:00",
        width = 100,
        height = 100,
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

    private fun sampleUgoira(
        id: Long,
        title: String,
        authorId: Long,
        authorName: String,
    ): Illust = Illust(
        id = id,
        title = title,
        type = "ugoira",
        page_count = 1,
        create_date = "2026-05-01T12:00:00+09:00",
        width = 100,
        height = 100,
        x_restrict = 0,
        illust_ai_type = 1,
        user = User(id = authorId, name = authorName),
        image_urls = ImageUrls(large = "https://i.pximg.net/img-master/img/${id}_p0.jpg"),
        meta_single_page = MetaSinglePage(original_image_url = "https://i.pximg.net/img-original/img/${id}_p0.jpg"),
        visible = true,
    )

    /** 最小合法 1x1 JPEG 字节流 + 自定义注释字节，保证 MediaProvider 识别为合法 image/jpeg 且不同文件字节可区分。 */
    private fun tinyJpegBytes(markerByte: Int): ByteArray {
        val bmp = android.graphics.Bitmap.createBitmap(4, 4, android.graphics.Bitmap.Config.ARGB_8888)
        bmp.eraseColor(android.graphics.Color.rgb(markerByte, 128, 255 - markerByte))
        val out = ByteArrayOutputStream()
        bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, out)
        bmp.recycle()
        return out.toByteArray()
    }

    /** 带合法 ISO BMFF ftyp box 的最小 MP4 字节流，确保 MediaProvider 接受 video/mp4 插入。 */
    private fun tinyMp4Bytes(): ByteArray = byteArrayOf(
        0x00, 0x00, 0x00, 0x18, 0x66, 0x74, 0x79, 0x70, // size=24, 'ftyp'
        0x6D, 0x70, 0x34, 0x32, 0x00, 0x00, 0x00, 0x00, // 'mp42', minor=0
        0x6D, 0x70, 0x34, 0x32, 0x69, 0x73, 0x6F, 0x6D, // 'mp42', 'isom'
        0x00, 0x00, 0x00, 0x08, 0x6D, 0x64, 0x61, 0x74, // size=8, 'mdat'
    )
}
