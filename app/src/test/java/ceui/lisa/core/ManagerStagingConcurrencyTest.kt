package ceui.lisa.core

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.room.Room
import ceui.lisa.BuildConfig
import ceui.lisa.activities.Shaft
import ceui.lisa.database.AppDatabase
import ceui.lisa.download.DownloadFileFactory
import ceui.lisa.helper.Android10DownloadFactory22
import ceui.lisa.helper.SAFactory
import ceui.lisa.utils.Settings
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.api.model.Illust
import ceui.pixiv.download.Downloads
import ceui.pixiv.download.DownloadsRegistry
import ceui.pixiv.download.StageStore
import ceui.pixiv.download.backend.StorageBackend
import ceui.pixiv.download.config.DownloadItems
import ceui.pixiv.download.config.OverwritePolicy
import ceui.pixiv.download.model.RelativePath
import ceui.pixiv.download.toast.DownloadToastKind
import com.google.gson.Gson
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowStatFs
import org.robolectric.util.ReflectionHelpers

/**
 * 覆盖 [Manager] 真实 staging 路径的核心契约：
 * - [Manager.shouldUseStaging] 仅按目标是否 content:// 决定（含单流），file:// 与动图 zip 走直写；
 * - [Manager.startDownloadChain] 多任务并发写各自 `.part`、commit 前不调用 `factory.insert()`、
 *   发布完成后清理 stage 且目标字节完整；
 * - [Manager.runStagedTransfer] 命中本地缓存时从 offset 0 覆写旧 partial 并清 manifest；
 * - [Manager.runStagedTransfer] 预检发现脏 overshoot 时重置并整段重下，正常 partial 走 206 + If-Range 续传；
 * - [Manager.startDownloadChain] 同 URL 单主锁阻止两条并发写穿同一个 `.part`；
 * - [Manager.openStageStream] cacheDir 被外部清理时的重建/拒绝续传语义。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ManagerStagingConcurrencyTest.TestApplication::class)
@LooperMode(LooperMode.Mode.PAUSED)
class ManagerStagingConcurrencyTest {
    class TestApplication : Shaft() {
        override fun onCreate() = Unit
    }

    @get:Rule
    val temp = TemporaryFolder()

    private val context get() = RuntimeEnvironment.getApplication() as TestApplication
    private lateinit var db: AppDatabase
    private lateinit var manager: Manager
    private var previousSettings: Settings? = null
    private var previousGson: Gson? = null
    private var previousContext: Context? = null

    @Before
    fun setUp() {
        previousSettings = Shaft.sSettings
        previousGson = Shaft.sGson
        previousContext = Shaft.getContext()
        Shaft.sSettings = Settings().apply { downloadLimitType = 2 }
        Shaft.sGson = Gson()
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", context)
        ReflectionHelpers.setField(context, "analytics", Analytics(context))
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        ReflectionHelpers.setStaticField(AppDatabase::class.java, "INSTANCE", db)
        listOfNotNull(context.cacheDir, context.externalCacheDir).forEach {
            ShadowStatFs.registerStats(it.path, 1_000_000, 1_000_000, 1_000_000)
        }
        manager = ReflectionHelpers.callConstructor(Manager::class.java)
        ReflectionHelpers.setField(manager, "content", CopyOnWriteArrayList<DownloadItem>())
        stageDir().deleteRecursively()
    }

    @After
    fun tearDown() {
        manager.stopAll()
        shadowOf(Looper.getMainLooper()).idle()
        stageDir().deleteRecursively()
        DownloadsRegistry.invalidateBackends()
        AppDatabase.destroyInstance()
        db.close()
        Shaft.sSettings = previousSettings
        Shaft.sGson = previousGson
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", previousContext)
    }

    // ---------- shouldUseStaging：真实生产判定 ----------

    @Test
    fun `shouldUseStaging follows targetIsContent across factories and concurrency settings`() {
        val illustItem = newItem(id = 1001L, page = 0, url = "https://example.test/1001_p0.png")
        val gifItem = newItem(id = 1002L, page = 0, url = "https://example.test/1002.zip", type = "ugoira")

        val contentBackend = FakeBackend(temp.newFile(), contentScheme = true)
        val fileBackend = FakeBackend(temp.newFile(), contentScheme = false)

        val mediaStoreFactory = android10Factory(illustItem, contentBackend)
        val legacyFileFactory = android10Factory(illustItem, fileBackend)
        val gifFactory = android10Factory(gifItem, contentBackend)
        val safFactory = safFactory(illustItem, contentBackend)
        val defaultFactory = object : DownloadFileFactory {
            override fun query(): Uri? = null
            override fun insert(): Uri = Uri.fromFile(temp.newFile())
            override fun getFileUri(): Uri = insert()
        }

        // 单流 (maxConc=1) 到高并发 (maxConc=16) 口径一致：content:// 一律 staging，file:// / gif 直写。
        for (concurrency in listOf(1, 2, 3, 8, Settings.MAX_CONCURRENT_DOWNLOADS)) {
            Shaft.sSettings.maxConcurrentDownloads = concurrency
            assertEquals(concurrency, Shaft.sSettings.maxConcurrentDownloads)
            assertTrue("maxConc=$concurrency MediaStore MUST stage", Manager.shouldUseStaging(mediaStoreFactory))
            assertTrue("maxConc=$concurrency SAF MUST stage", Manager.shouldUseStaging(safFactory))
            assertFalse("maxConc=$concurrency file:// MUST NOT stage", Manager.shouldUseStaging(legacyFileFactory))
            assertFalse("maxConc=$concurrency ugoira zip MUST NOT stage", Manager.shouldUseStaging(gifFactory))
            assertFalse("maxConc=$concurrency default factory MUST NOT stage", Manager.shouldUseStaging(defaultFactory))
            assertFalse("null factory MUST NOT stage", Manager.shouldUseStaging(null))
        }
        Shaft.sSettings.maxConcurrentDownloads = 0
        assertEquals(1, Shaft.sSettings.maxConcurrentDownloads)
        Shaft.sSettings.maxConcurrentDownloads = Settings.MAX_CONCURRENT_DOWNLOADS + 10
        assertEquals(Settings.MAX_CONCURRENT_DOWNLOADS, Shaft.sSettings.maxConcurrentDownloads)
    }

    // ---------- startDownloadChain：真实并发 staging + 延迟 insert + 串行 commit ----------

    @Test
    fun `startDownloadChain stages concurrent downloads in parallel before serialized commit`() {
        val count = 5
        val payloads = (0 until count).map { i -> validPngBytes(tag = "concurrent-image-$i-${"x".repeat(256 + i * 31)}") }
        val items = (0 until count).map { i ->
            newItem(id = 2000L + i, page = i, url = "https://example.test/batch/2000_p$i.png")
        }
        val previous = manager.completedPages
        val previousBatch = manager.completedBatchPages
        // TestApplication 跳过了 Toaster 初始化。仅关闭完成提示，保留普通下载的计数路径。
        Shaft.sSettings.mutedDownloadToasts = linkedSetOf(DownloadToastKind.DOWNLOAD_DONE.name)
        items.first().isSilent = false
        val commitLock = Any()
        val insertsDuringFetch = AtomicInteger(0)
        val allEnteredFetch = CountDownLatch(count)
        val activeFetches = AtomicInteger(0)
        val maxConcurrentFetches = AtomicInteger(0)

        val backends = (0 until count).map {
            FakeBackend(temp.newFile(), contentScheme = true, commitLock = commitLock)
        }
        val factories = items.mapIndexed { i, item -> android10Factory(item, backends[i]) }

        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val idx = items.indexOfFirst { it.url == req.url.toString() }
            assertTrue("unexpected url ${req.url}", idx >= 0)
            // 同步栅栏保证 5 条真实传输同时在 IO 线程拉流写各自的 .part；
            // 若 staging 被意外串行化，这里会超时暴露回归。
            val body = object : ResponseBody() {
                private val bytes = payloads[idx]
                private val source = object : Source {
                    private var offset = 0
                    private var barrierPassed = false
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        if (!barrierPassed) {
                            barrierPassed = true
                            // 在栅栏释放前全员均处于网络拉流阶段，任何一条都不应提前调用 factory.insert()。
                            if (backends.any { it.opens.get() > 0 }) {
                                insertsDuringFetch.incrementAndGet()
                            }
                            val cur = activeFetches.incrementAndGet()
                            maxConcurrentFetches.updateAndGet { prev -> maxOf(prev, cur) }
                            allEnteredFetch.countDown()
                            check(allEnteredFetch.await(10, TimeUnit.SECONDS)) {
                                "concurrent staged downloads did not overlap"
                            }
                            // 栅栏释放后其他条可能先读完并进入 commit；仅校验本条在读完前仍未触发 insert()。
                            if (backends[idx].opens.get() > 0) {
                                insertsDuringFetch.incrementAndGet()
                            }
                            activeFetches.decrementAndGet()
                        }
                        if (offset >= bytes.size) return -1L
                        val n = minOf(byteCount.toInt(), bytes.size - offset)
                        sink.write(bytes, offset, n)
                        offset += n
                        return n.toLong()
                    }
                    override fun timeout(): Timeout = Timeout.NONE
                    override fun close() = Unit
                }.buffer()
                override fun contentType(): MediaType? = null
                override fun contentLength(): Long = bytes.size.toLong()
                override fun source(): BufferedSource = source
            }
            response(req, 200, body)
        }.build()

        ReflectionHelpers.setField(manager, "mDownloadOkHttpClient", client)
        val content = ReflectionHelpers.getField<MutableList<DownloadItem>>(manager, "content")
        items.forEach { content.add(it) }

        items.forEachIndexed { i, item ->
            manager.startDownloadChain(context, item, factories[i], null, item.url, 0L, true)
        }
        awaitAllHandlesFinished()

        assertEquals("all $count staged workers must overlap during fetch", count, maxConcurrentFetches.get())
        assertEquals("batch pages are already counted by their queue row", previous + 1, manager.completedPages)
        assertEquals(previousBatch + count - 1, manager.completedBatchPages)
        assertEquals("factory.insert() must be deferred until commit", 0, insertsDuringFetch.get())
        items.forEachIndexed { i, item ->
            assertEquals("item $i should succeed", DownloadItem.DownloadState.SUCCESS, item.state)
            assertFalse("item $i should be removed from active content", manager.contentSnapshot().contains(item))
            assertEquals("backend $i should finish once", 1, backends[i].finishes.get())
            assertEquals("backend $i should never abort", 0, backends[i].aborts.get())
            assertArrayEquals("item $i committed bytes must match", payloads[i], backends[i].file.readBytes())
        }
        val leftover = stageDir().listFiles()?.toList().orEmpty()
        assertTrue("stageDir must be empty after publish, found $leftover", leftover.isEmpty())
    }

    @Test
    fun `only dispatchable waiting pages retain foreground work during a slow handoff`() {
        val first = newItem(1500L, 0, "https://example.test/first.png")
        val next = newItem(1500L, 1, "https://example.test/next.png").apply {
            state = DownloadItem.DownloadState.INIT
        }
        manager.content.add(next)
        assertFalse(manager.hasForegroundWork())
        assertTrue(manager.foregroundPages().isEmpty())
        manager.content.add(first)
        Shaft.sSettings.maxConcurrentDownloads = 1
        manager.triggerPump()
        assertEquals(listOf(next, first), manager.foregroundPages())
        manager.content.remove(first)
        assertTrue(manager.hasForegroundWork())
        assertEquals(listOf(next), manager.foregroundPages())
        manager.parkForNetwork()
        assertFalse(manager.hasForegroundWork())
        assertTrue(manager.foregroundPages().isEmpty())
        assertEquals(DownloadItem.DownloadState.INIT, next.state)
        next.isPaused = true
        manager.triggerPump()
        assertFalse(manager.hasForegroundWork())
    }

    @Test
    fun `pausing before preparation returns invalidates the old dispatch even after an immediate resume`() {
        val item = newItem(1500L, 0, "https://example.test/prepare.png")
        manager.content.add(item)
        val callbacks = mutableListOf<String>()
        val original = manager.PendingDispatch(item)
        original.post { callbacks += "before pause" }
        manager.stopAll()
        assertFalse(manager.isRunningHandle(item.uuid))
        assertFalse(manager.hasForegroundWork())

        item.isPaused = false
        val resumed = manager.PendingDispatch(item)
        original.post { callbacks += "late result" }
        resumed.post { callbacks += "resumed" }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("resumed"), callbacks)
        assertTrue(manager.isRunningHandle(item.uuid))

        manager.parkForNetwork()
        resumed.post { callbacks += "after network loss" }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("resumed"), callbacks)
        assertFalse(manager.isRunningHandle(item.uuid))
        assertEquals(DownloadItem.DownloadState.INIT, item.state)
    }

    @Test
    fun `TCP abort retries once from the validated checkpoint only on github`() {
        val bytes = validPngBytes("abort")
        val split = bytes.size / 2
        val url = "https://example.test/abort_p0.png"
        val item = newItem(id = 1500L, page = 0, url = url)
        val backend = FakeBackend(temp.newFile(), contentScheme = true)
        val dir = stageDir().apply { mkdirs() }
        val key = StageStore.keyForUrl(url)
        StageStore.partFile(dir, key).writeBytes(bytes.copyOf(split))
        StageStore.writeManifest(StageStore.metaFile(dir, key), StageStore.buildManifest(url, "\"v1\"", null, bytes.size.toLong()))
        val requests = CopyOnWriteArrayList<Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests.add(request)
            if (requests.size == 1) throw SocketException("Software caused connection abort")
            response(
                request,
                206,
                bytes.copyOfRange(split, bytes.size).toResponseBody(),
                contentRange = "bytes $split-${bytes.lastIndex}/${bytes.size}",
                etag = "\"v1\"",
            )
        }.build()
        ReflectionHelpers.setField(manager, "mDownloadOkHttpClient", client)
        manager.startDownloadChain(context, item, android10Factory(item, backend), null, url, 0L, true)
        awaitAllHandlesFinished()

        assertEquals(if (BuildConfig.IS_LITE) 1 else 2, requests.size)
        for (request in requests) {
            assertEquals("bytes=$split-", request.header("Range"))
            assertEquals("\"v1\"", request.header("If-Range"))
        }
        if (BuildConfig.IS_LITE) {
            assertEquals(DownloadItem.DownloadState.FAILED, item.state)
        } else {
            assertEquals(DownloadItem.DownloadState.SUCCESS, item.state)
            assertArrayEquals(bytes, backend.file.readBytes())
            assertEquals(1, backend.finishes.get())
        }
    }

    @Test
    fun `persistent TCP abort stops after one reconnect`() {
        val item = newItem(id = 1501L, page = 0, url = "https://example.test/broken_p0.png")
        val backend = FakeBackend(temp.newFile(), contentScheme = true)
        val calls = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor {
            calls.incrementAndGet()
            throw SocketException("Software caused connection abort")
        }.build()
        ReflectionHelpers.setField(manager, "mDownloadOkHttpClient", client)
        manager.startDownloadChain(context, item, android10Factory(item, backend), null, item.url, 0L, true)
        awaitAllHandlesFinished()
        assertEquals(if (BuildConfig.IS_LITE) 1 else 2, calls.get())
        assertEquals(DownloadItem.DownloadState.FAILED, item.state)
        assertEquals(0, backend.opens.get())
    }

    // ---------- runStagedTransfer：本地缓存命中覆写旧 partial + 删旧 manifest ----------

    @Test
    fun `runStagedTransfer with cachedFile overwrites leftover partial stage and clears stale manifest`() {
        val expected = validPngBytes(tag = "cached-file-payload")
        val cachedFile = temp.newFile("glide-cache.png").apply { writeBytes(expected) }
        val url = "https://example.test/cached_p0.png"
        val item = newItem(id = 3001L, page = 0, url = url)
        val backend = FakeBackend(temp.newFile(), contentScheme = true)
        val factory = android10Factory(item, backend)

        val dir = stageDir().apply { mkdirs() }
        val key = StageStore.keyForUrl(url)
        val stageFile = StageStore.partFile(dir, key)
        val metaFile = StageStore.metaFile(dir, key)
        // 预先种入 15KB 脏 partial + 旧 manifest：若本地缓存路径错误走了 append，提交的字节会被污染。
        stageFile.writeBytes(ByteArray(15 * 1024) { 0xFF.toByte() })
        StageStore.writeManifest(metaFile, StageStore.buildManifest(url, "\"stale\"", null, 999_999L))

        val failIfNetworkCalled = OkHttpClient.Builder().addInterceptor {
            throw AssertionError("cachedFile staged copy must not hit network")
        }.build()
        val emitter = RecordingEmitter()

        manager.runStagedTransfer(
            context,
            item,
            factory,
            cachedFile,
            url,
            dir,
            key,
            stageFile,
            metaFile,
            failIfNetworkCalled,
            emitter,
            true,
        )

        assertTrue("transfer should complete", emitter.completed)
        assertFalse("stale manifest must be deleted before local copy", metaFile.exists())
        assertArrayEquals("stageFile must contain exact cachedFile bytes", expected, stageFile.readBytes())
        assertArrayEquals("committed target must match cachedFile bytes", expected, backend.file.readBytes())
    }

    // ---------- runStagedTransfer：预检 overshoot 重置 & 206 If-Range 续传 ----------

    @Test
    fun `runStagedTransfer resets oversized dirty stage and fetches fresh without Range header`() {
        val expected = validPngBytes(tag = "fresh-after-overshoot")
        val url = "https://example.test/overshoot_p0.png"
        val item = newItem(id = 3002L, page = 0, url = url)
        val backend = FakeBackend(temp.newFile(), contentScheme = true)
        val factory = android10Factory(item, backend)

        val dir = stageDir().apply { mkdirs() }
        val key = StageStore.keyForUrl(url)
        val stageFile = StageStore.partFile(dir, key)
        val metaFile = StageStore.metaFile(dir, key)
        stageFile.writeBytes(ByteArray(expected.size + 64) { 0xAB.toByte() })
        StageStore.writeManifest(metaFile, StageStore.buildManifest(url, "\"v1\"", null, expected.size.toLong()))

        var seenRange: String? = "unset"
        var requests = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests++
            seenRange = chain.request().header("Range")
            response(chain.request(), 200, expected.toResponseBody(), etag = "\"v2\"")
        }.build()
        val emitter = RecordingEmitter()

        manager.runStagedTransfer(
            context,
            item,
            factory,
            null,
            url,
            dir,
            key,
            stageFile,
            metaFile,
            client,
            emitter,
            true,
        )

        assertTrue("transfer should complete", emitter.completed)
        assertEquals(1, requests)
        assertNull("oversized stage must be reset so request omits Range", seenRange)
        assertArrayEquals(expected, backend.file.readBytes())
    }

    @Test
    fun `runStagedTransfer resumes partial stage via 206 Range and If-Range validator`() {
        val expected = validPngBytes(tag = "resumed-via-206")
        val split = expected.size / 2
        val url = "https://example.test/resume_p0.png"
        val item = newItem(id = 3003L, page = 0, url = url)
        val backend = FakeBackend(temp.newFile(), contentScheme = true)
        val factory = android10Factory(item, backend)

        val dir = stageDir().apply { mkdirs() }
        val key = StageStore.keyForUrl(url)
        val stageFile = StageStore.partFile(dir, key)
        val metaFile = StageStore.metaFile(dir, key)
        stageFile.writeBytes(expected.copyOfRange(0, split))
        StageStore.writeManifest(metaFile, StageStore.buildManifest(url, "\"etag-v1\"", null, expected.size.toLong()))

        var capturedRange: String? = null
        var capturedIfRange: String? = null
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            capturedRange = req.header("Range")
            capturedIfRange = req.header("If-Range")
            val tail = expected.copyOfRange(split, expected.size)
            response(
                req,
                206,
                tail.toResponseBody(),
                contentRange = "bytes $split-${expected.lastIndex}/${expected.size}",
                etag = "\"etag-v1\"",
            )
        }.build()
        val emitter = RecordingEmitter()

        manager.runStagedTransfer(
            context,
            item,
            factory,
            null,
            url,
            dir,
            key,
            stageFile,
            metaFile,
            client,
            emitter,
            true,
        )

        assertTrue("resumed transfer should complete", emitter.completed)
        assertEquals("bytes=$split-", capturedRange)
        assertEquals("\"etag-v1\"", capturedIfRange)
        assertArrayEquals(expected, backend.file.readBytes())
    }

    // ---------- startDownloadChain：同 URL 单主锁防写穿 ----------

    @Test
    fun `startDownloadChain defers duplicate concurrent stage key and releases it on finish`() {
        val expected = validPngBytes(tag = "single-writer-lock")
        val url = "https://example.test/duplicate_p0.png"
        val first = newItem(id = 4001L, page = 0, url = url)
        val duplicate = newItem(id = 4001L, page = 0, url = url)
        val firstBackend = FakeBackend(temp.newFile(), contentScheme = true)
        val dupBackend = FakeBackend(temp.newFile(), contentScheme = true)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val requestCount = AtomicInteger(0)

        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requestCount.incrementAndGet()
            val body = object : ResponseBody() {
                private val source = object : Source {
                    private var written = false
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        if (written) return -1L
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                        written = true
                        sink.write(expected)
                        return expected.size.toLong()
                    }
                    override fun timeout(): Timeout = Timeout.NONE
                    override fun close() = Unit
                }.buffer()
                override fun contentType(): MediaType? = null
                override fun contentLength(): Long = expected.size.toLong()
                override fun source(): BufferedSource = source
            }
            response(chain.request(), 200, body)
        }.build()

        ReflectionHelpers.setField(manager, "mDownloadOkHttpClient", client)
        val content = ReflectionHelpers.getField<MutableList<DownloadItem>>(manager, "content")
        content.add(first)
        content.add(duplicate)

        try {
            manager.startDownloadChain(context, first, android10Factory(first, firstBackend), null, url, 0L, true)
            assertTrue("first transfer should enter network read", entered.await(10, TimeUnit.SECONDS))

            // 同一 URL 在 stage key 占用期间再次启动，必须立即 defer（不发网络、不写 .part）。
            manager.startDownloadChain(context, duplicate, android10Factory(duplicate, dupBackend), null, url, 0L, true)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(DownloadItem.DownloadState.FAILED, duplicate.state)
            assertEquals("duplicate must not trigger a concurrent fetch", 1, requestCount.get())
        } finally {
            release.countDown()
        }

        awaitAllHandlesFinished()
        assertEquals(DownloadItem.DownloadState.SUCCESS, first.state)
        assertArrayEquals(expected, firstBackend.file.readBytes())
        // 第一条结束后单主锁必须已释放，外部可正常重新获取。
        assertTrue("stage key lock must be released after completion", manager.tryAcquireUrlWrite(url))
        manager.releaseUrlWrite(url)
    }

    // ---------- openStageStream：cacheDir 被外部抹掉时的兜底 ----------

    @Test
    fun `openStageStream — fresh download recreates parent dir wiped by cache cleanup`() {
        val parent = File(temp.root, "stage_wipe_fresh").apply { mkdirs() }
        val stageFile = File(parent, "uuid-abc.part")
        assertTrue(parent.delete())
        check(!parent.exists())

        val out = Manager.openStageStream(stageFile, 0L)
        out.use { it.write(byteArrayOf(1, 2, 3, 4, 5)) }

        assertTrue("parent dir should be recreated", parent.isDirectory)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), stageFile.readBytes())
    }

    @Test
    fun `openStageStream — resume path refuses to recreate dir, throws to force fresh retry`() {
        val parent = File(temp.root, "stage_wipe_resume").apply { mkdirs() }
        val stageFile = File(parent, "uuid-xyz.part")
        assertTrue(parent.delete())
        check(!parent.exists())

        var threw = false
        try {
            Manager.openStageStream(stageFile, 1024L).close()
        } catch (_: FileNotFoundException) {
            threw = true
        }
        assertTrue("openStageStream MUST throw on resume + wiped dir, not recreate", threw)
        assertFalse("parent dir must NOT be recreated on resume path", parent.exists())
        assertFalse("stage file must NOT exist after refused resume", stageFile.exists())
    }

    @Test
    fun `openStageStream — normal path unchanged for both fresh and append modes`() {
        val parent = File(temp.root, "stage_normal").apply { mkdirs() }
        val stageFile = File(parent, "uuid-norm.part")

        Manager.openStageStream(stageFile, 0L).use { it.write(byteArrayOf(10, 20)) }
        assertArrayEquals(byteArrayOf(10, 20), stageFile.readBytes())

        Manager.openStageStream(stageFile, 2L).use { it.write(byteArrayOf(30, 40)) }
        assertArrayEquals(byteArrayOf(10, 20, 30, 40), stageFile.readBytes())
    }

    // ---------- 测试夹具 ----------

    private fun stageDir(): File = File(context.cacheDir, StageStore.STAGE_DIR_NAME)

    private fun newItem(id: Long, page: Int, url: String, type: String = "illust"): DownloadItem =
        DownloadItem(Illust(id = id, title = "staging-$id", type = type, page_count = 1), page).apply {
            this.url = url
            isSilent = true
            state = DownloadItem.DownloadState.DOWNLOADING
        }

    private fun android10Factory(item: DownloadItem, backend: StorageBackend): Android10DownloadFactory22 {
        val factory = Android10DownloadFactory22(context, item)
        if (!item.illust.isGif()) {
            val plan = Downloads.Plan(
                DownloadItems.illustPage(item.illust, item.index, item.url),
                RelativePath.parse("staging_${item.illust.id}_p${item.index}.png"),
                backend,
                OverwritePolicy.Replace,
                false,
            )
            ReflectionHelpers.setField(factory, "plan", plan)
        }
        return factory
    }

    private fun safFactory(item: DownloadItem, backend: StorageBackend): SAFactory {
        val plan = Downloads.Plan(
            DownloadItems.illustPage(item.illust, item.index, item.url),
            RelativePath.parse("saf_${item.illust.id}_p${item.index}.png"),
            backend,
            OverwritePolicy.Replace,
            false,
        )
        return SAFactory(context, item).also { ReflectionHelpers.setField(it, "mPlan", plan) }
    }

    private fun response(
        request: Request,
        code: Int,
        body: ResponseBody,
        contentRange: String? = null,
        etag: String? = null,
    ): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("fixture")
        .body(body)
        .apply {
            if (contentRange != null) header("Content-Range", contentRange)
            if (etag != null) header("ETag", etag)
        }
        .build()

    private fun awaitAllHandlesFinished() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        val handles = ReflectionHelpers.getField<ConcurrentHashMap<String, *>>(manager, "handles")
        while (handles.isNotEmpty() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue("all download handles must finish, remaining=${handles.keys}", handles.isEmpty())
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** 构造合法且带唯一文本块的 PNG，可通过真实 ImageIntegrityValidator 校验并区分并发负载。 */
    private fun validPngBytes(tag: String): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { data ->
            data.write(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 13, 10, 26, 10))
            fun chunk(type: String, payload: ByteArray) {
                val typeBytes = type.toByteArray(Charsets.US_ASCII)
                data.writeInt(payload.size)
                data.write(typeBytes)
                data.write(payload)
                val crc = CRC32().apply {
                    update(typeBytes)
                    update(payload)
                }.value.toInt()
                data.writeInt(crc)
            }
            chunk(
                "IHDR",
                ByteArray(13).apply {
                    this[3] = 1
                    this[7] = 1
                    this[8] = 8
                    this[9] = 6
                },
            )
            chunk("tEXt", "Comment\u0000$tag".toByteArray(Charsets.ISO_8859_1))
            val compressed = ByteArrayOutputStream().also { buf ->
                DeflaterOutputStream(buf).use { it.write(ByteArray(5)) }
            }.toByteArray()
            chunk("IDAT", compressed)
            chunk("IEND", ByteArray(0))
        }
        return out.toByteArray()
    }

    private class RecordingEmitter : DownloadEmitter {
        val values = mutableListOf<String>()
        var completed = false
        override fun onNext(value: String) {
            values.add(value)
        }
        override fun onComplete() {
            completed = true
        }
        override fun onError(error: Throwable): Unit = throw AssertionError(error)
        override fun tryOnError(error: Throwable) = onError(error)
        override fun isDisposed(): Boolean = false
    }

    private class FakeBackend(
        val file: File,
        private val contentScheme: Boolean,
        private val commitLock: Any = Any(),
    ) : StorageBackend {
        override val isContentScheme: Boolean = contentScheme
        val opens = AtomicInteger(0)
        val finishes = AtomicInteger(0)
        val aborts = AtomicInteger(0)

        override fun exists(relPath: RelativePath): Boolean = false

        override fun delete(relPath: RelativePath): Boolean = file.delete()

        override fun open(relPath: RelativePath, mime: String): StorageBackend.WriteHandle =
            synchronized(commitLock) {
                opens.incrementAndGet()
                StorageBackend.WriteHandle(
                    uri = Uri.fromFile(file),
                    stream = file.outputStream(),
                    onFinish = {
                        synchronized(commitLock) {
                            finishes.incrementAndGet()
                        }
                    },
                    onAbort = {
                        synchronized(commitLock) {
                            aborts.incrementAndGet()
                            file.delete()
                        }
                    },
                )
            }
    }
}
