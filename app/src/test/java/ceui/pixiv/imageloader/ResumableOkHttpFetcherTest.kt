package ceui.pixiv.imageloader

import ceui.pixiv.download.ImageRangeRequestTiming
import ceui.pixiv.download.ParallelRangeTransfer
import ceui.pixiv.download.StageStore
import ceui.pixiv.download.repairablePngBytes
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ResumableOkHttpFetcherTest {

    private lateinit var server: MockWebServer
    private lateinit var cacheDir: File
    private lateinit var stagingDir: File
    private val client = OkHttpClient.Builder()
        .eventListener(ImageRangeRequestTiming.LISTENER)
        .readTimeout(2, TimeUnit.SECONDS)
        .build()

    private val payload = ByteArray(1000) { (it % 251).toByte() }
    private val etag = "\"v1-orig\""

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        cacheDir = File.createTempFile("cache_test_", "_d").apply {
            delete()
            mkdirs()
        }
        stagingDir = File.createTempFile("staging_test_", "_d").apply {
            delete()
            mkdirs()
        }
    }

    @After
    fun tearDown() {
        server.shutdown()
        cacheDir.listFiles()?.forEach { it.delete() }
        cacheDir.delete()
        stagingDir.listFiles()?.forEach { it.delete() }
        stagingDir.delete()
    }

    private fun testFetcher(directConnect: Boolean = true): ResumableOkHttpFetcher = ResumableOkHttpFetcher(
        clientProvider = { client },
        contextProvider = { error("Context not expected in unit test") },
        cacheDirProvider = { cacheDir },
        stagingDirProvider = { stagingDir },
        directConnectProvider = { directConnect },
    )

    private fun testUrl(): String = server.url("/img-original/img/2026/01/01/00/00/00/12345_p0.jpg").toString()

    @Test
    fun `fresh original assembles concurrently requested ranges in byte order`() = runTest {
        val original = ByteArray(768 * 1024 + 7) { (it % 251).toByte() }
        val requests = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range") ?: return MockResponse()
                    .setHeader("ETag", etag)
                    .setBody(Buffer().write(original))

                requests.countDown()
                if (!requests.await(2, TimeUnit.SECONDS)) return MockResponse().setResponseCode(500)
                if (request.getHeader("If-Range") != etag) return MockResponse().setResponseCode(412)
                val (start, end) = range.removePrefix("bytes=").split("-").map(String::toInt)
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("ETag", etag)
                    .setHeader("Content-Range", "bytes $start-$end/${original.size}")
                    .setBody(Buffer().write(original, start, end - start + 1))
            }
        }

        val file = testFetcher().fetch(testUrl()) {}
        assertArrayEquals(original, file.readBytes())
        assertEquals(2, server.requestCount)
        assertEquals(0, requests.count)
        assertTrue(stagingDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `large original splits into four concurrent streams`() = runTest {
        val original = ByteArray(1024 * 1024 + 13) { (it % 251).toByte() }
        val ranges = ConcurrentHashMap.newKeySet<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range") ?: return MockResponse()
                    .setHeader("ETag", etag)
                    .setBody(Buffer().write(original))
                ranges += range
                if (request.getHeader("If-Range") != etag) return MockResponse().setResponseCode(412)
                val (start, end) = range.removePrefix("bytes=").split("-").map(String::toInt)
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("ETag", etag)
                    .setHeader("Content-Range", "bytes $start-$end/${original.size}")
                    .setBody(Buffer().write(original, start, end - start + 1))
            }
        }

        val file = testFetcher().fetch(testUrl()) {}
        assertArrayEquals(original, file.readBytes())
        assertEquals(4, server.requestCount)
        assertEquals(3, ranges.size)
        assertTrue(stagingDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `non-direct medium original finishes on original stream when fast`() = runTest {
        val original = ByteArray(1536 * 1024 + 9) { (it % 251).toByte() }
        server.enqueue(MockResponse().setHeader("ETag", etag).setBody(Buffer().write(original)))

        val file = testFetcher(directConnect = false).fetch(testUrl()) {}
        assertArrayEquals(original, file.readBytes())
        assertEquals(1, server.requestCount)
        assertTrue(stagingDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `non-direct slow medium original wakes standby range`() = runTest {
        val original = ByteArray(512 * 1024) { (it % 251).toByte() }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range") ?: return MockResponse()
                    .setHeader("ETag", etag)
                    .setBody(Buffer().write(original))
                    .throttleBody(32 * 1024, 150, TimeUnit.MILLISECONDS)
                val (start, end) = range.removePrefix("bytes=").split("-").map(String::toInt)
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("ETag", etag)
                    .setHeader("Content-Range", "bytes $start-$end/${original.size}")
                    .setBody(Buffer().write(original, start, end - start + 1))
            }
        }

        val file = testFetcher(directConnect = false).fetch(testUrl()) {}
        assertArrayEquals(original, file.readBytes())
        assertEquals(2, server.requestCount)
        assertTrue(stagingDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `non-direct huge original splits into four concurrent streams`() = runTest {
        val original = ByteArray(4 * 1024 * 1024 + 13) { (it % 251).toByte() }
        val ranges = ConcurrentHashMap.newKeySet<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range") ?: return MockResponse()
                    .setHeader("ETag", etag)
                    .setBody(Buffer().write(original))
                ranges += range
                val (start, end) = range.removePrefix("bytes=").split("-").map(String::toInt)
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("ETag", etag)
                    .setHeader("Content-Range", "bytes $start-$end/${original.size}")
                    .setBody(Buffer().write(original, start, end - start + 1))
            }
        }

        val file = testFetcher(directConnect = false).fetch(testUrl()) {}
        assertArrayEquals(original, file.readBytes())
        assertEquals(4, server.requestCount)
        assertEquals(3, ranges.size)
        assertTrue(stagingDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `a server ignoring image ranges keeps reading the original response`() = runTest {
        val original = ByteArray(512 * 1024) { (it % 251).toByte() }
        val fullRequests = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.getHeader("Range") == null) fullRequests.incrementAndGet()
                return MockResponse()
                    .setHeader("ETag", etag)
                    .setBody(Buffer().write(original))
            }
        }

        val file = testFetcher().fetch(testUrl()) {}
        assertArrayEquals(original, file.readBytes())
        assertEquals(1, fullRequests.get())
        assertEquals(2, server.requestCount)
        assertTrue(stagingDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `fresh png with an unrecognized source trailer is cached byte for byte`() = runTest {
        val original = repairablePngBytes().first + "source attachment".toByteArray()
        server.enqueue(MockResponse().setChunkedBody(Buffer().write(original), 32))

        val file = testFetcher().fetch(testUrl()) {}

        assertArrayEquals(original, file.readBytes())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `completed partial with an unknown png trailer is fetched again from the start`() = runTest {
        val url = testUrl()
        val key = StageStore.keyForUrl(url)
        val original = repairablePngBytes().first + "source attachment".toByteArray()
        val staged = original.copyOf().apply { this[lastIndex] = 0 }
        StageStore.partFile(stagingDir, key).writeBytes(staged)
        StageStore.writeManifest(
            StageStore.metaFile(stagingDir, key),
            StageStore.buildManifest(url, etag, null, original.size.toLong()),
        )
        server.enqueue(MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */${original.size}"))
        server.enqueue(MockResponse().setBody(Buffer().write(original)))

        val file = testFetcher().fetch(url) {}

        assertArrayEquals(original, file.readBytes())
        assertEquals(2, server.requestCount)
        assertEquals("bytes=${original.size}-", server.takeRequest().getHeader("Range"))
        assertNull(server.takeRequest().getHeader("Range"))
    }

    @Test
    fun `fresh download from scratch commits completed file`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse()
                .setResponseCode(200)
                .setHeader("ETag", etag)
                .setHeader("Content-Length", payload.size)
                .setBody(Buffer().write(payload))
        }

        val progressList = mutableListOf<Int>()
        val fetcher = testFetcher()
        val file = fetcher.fetch(testUrl()) { progressList.add(it) }

        assertTrue(file.exists())
        assertEquals(1000L, file.length())
        assertArrayEquals(payload, file.readBytes())
        assertTrue(progressList.isNotEmpty())
        assertEquals(emptyList<File>(), stagingDir.listFiles()?.toList() ?: emptyList<File>())
    }

    @Test
    fun `resumes from partial file when server responds 206`() = runTest {
        val url = testUrl()
        val key = StageStore.keyForUrl(url)
        val partFile = StageStore.partFile(stagingDir, key)
        val metaFile = StageStore.metaFile(stagingDir, key)

        val half = 500
        FileOutputStream(partFile).use { it.write(payload, 0, half) }
        StageStore.writeManifest(metaFile, StageStore.buildManifest(url, etag, null, 1000L))

        var requestedRange: String? = null
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestedRange = request.getHeader("Range")
                val tail = payload.copyOfRange(half, payload.size)
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("ETag", etag)
                    .setHeader("Content-Range", "bytes 500-999/1000")
                    .setHeader("Content-Length", tail.size)
                    .setBody(Buffer().write(tail))
            }
        }

        val progressList = mutableListOf<Int>()
        val fetcher = testFetcher()
        val file = fetcher.fetch(url) { progressList.add(it) }

        assertEquals("bytes=500-", requestedRange)
        assertTrue(file.exists())
        assertEquals(1000L, file.length())
        assertArrayEquals(payload, file.readBytes())
        assertTrue(progressList.any { it >= 50 })
    }

    @Test
    fun `completes directly when server returns 416 with matching total`() = runTest {
        val url = testUrl()
        val key = StageStore.keyForUrl(url)
        val partFile = StageStore.partFile(stagingDir, key)
        val metaFile = StageStore.metaFile(stagingDir, key)

        FileOutputStream(partFile).use { it.write(payload) }
        StageStore.writeManifest(metaFile, StageStore.buildManifest(url, etag, null, 1000L))

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse()
                .setResponseCode(416)
                .setHeader("Content-Range", "bytes */1000")
        }

        val fetcher = testFetcher()
        val file = fetcher.fetch(url) {}

        assertTrue(file.exists())
        assertEquals(1000L, file.length())
        assertArrayEquals(payload, file.readBytes())
    }

    @Test
    fun `restarts fresh when server ignores range and returns 200`() = runTest {
        val url = testUrl()
        val key = StageStore.keyForUrl(url)
        val partFile = StageStore.partFile(stagingDir, key)
        val metaFile = StageStore.metaFile(stagingDir, key)

        FileOutputStream(partFile).use { it.write(ByteArray(300) { 0xFF.toByte() }) }
        StageStore.writeManifest(metaFile, StageStore.buildManifest(url, etag, null, 1000L))

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse()
                .setResponseCode(200)
                .setHeader("ETag", "\"v2-new\"")
                .setHeader("Content-Length", payload.size)
                .setBody(Buffer().write(payload))
        }

        val fetcher = testFetcher()
        val file = fetcher.fetch(url) {}

        assertTrue(file.exists())
        assertEquals(1000L, file.length())
        assertArrayEquals(payload, file.readBytes())
    }

    // 字节进度是「正在下载」单张保存卡「已下载 / 总大小」的唯一来源（#1316）。

    @Test
    fun `byte progress reports bytes read against declared total`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse()
                .setResponseCode(200)
                .setHeader("ETag", etag)
                .setHeader("Content-Length", payload.size)
                .setBody(Buffer().write(payload))
        }

        val progress = mutableListOf<ImageFetcher.Progress>()
        testFetcher().fetchWithProgress(testUrl()) { progress.add(it) }

        assertTrue(progress.isNotEmpty())
        assertTrue(progress.all { it.totalBytes == 1000L })
        assertEquals(progress.map { it.bytesRead }.sorted(), progress.map { it.bytesRead })
        assertEquals(1000L, progress.last().bytesRead)
        assertTrue(progress.all { it.percent in 0..99 })
    }

    @Test
    fun `byte progress without content length probes total via range 0-0`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.getHeader("Range") == "bytes=0-0") {
                    return MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Range", "bytes 0-0/${payload.size}")
                        .setBody(Buffer().write(payload, 0, 1))
                }
                return MockResponse()
                    .setResponseCode(200)
                    .setChunkedBody(Buffer().write(payload), 128)
                    .throttleBody(128, 80, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
        }

        val progress = mutableListOf<ImageFetcher.Progress>()
        val file = testFetcher().fetchWithProgress(testUrl()) { progress.add(it) }

        assertEquals(1000L, file.length())
        assertTrue(progress.any { it.totalBytes == 1000L && it.percent > 0 })
        assertTrue(
            progress.zipWithNext().all { (previous, next) ->
                previous.bytesRead <= next.bytesRead && previous.totalBytes <= next.totalBytes
            }
        )
        assertEquals(1000L, progress.last().bytesRead)
    }

    @Test
    fun `byte progress without content length keeps total unknown and percent at zero`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse()
                .setResponseCode(200)
                .setChunkedBody(Buffer().write(payload), 128)
        }

        val progress = mutableListOf<ImageFetcher.Progress>()
        val file = testFetcher().fetchWithProgress(testUrl()) { progress.add(it) }

        assertEquals(1000L, file.length())
        assertTrue(progress.all { it.totalBytes < 0 })
        assertTrue(progress.all { it.percent == 0 })
        assertEquals(1000L, progress.last().bytesRead)
    }

    @Test
    fun `byte progress on resume starts from the partial offset`() = runTest {
        val url = testUrl()
        val key = StageStore.keyForUrl(url)
        val half = 500
        FileOutputStream(StageStore.partFile(stagingDir, key)).use { it.write(payload, 0, half) }
        StageStore.writeManifest(StageStore.metaFile(stagingDir, key), StageStore.buildManifest(url, etag, null, 1000L))

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val tail = payload.copyOfRange(half, payload.size)
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("ETag", etag)
                    .setHeader("Content-Range", "bytes 500-999/1000")
                    .setHeader("Content-Length", tail.size)
                    .setBody(Buffer().write(tail))
            }
        }

        val progress = mutableListOf<ImageFetcher.Progress>()
        testFetcher().fetchWithProgress(url) { progress.add(it) }

        assertEquals(ImageFetcher.Progress(50, 500L, 1000L), progress.first())
        assertEquals(1000L, progress.last().bytesRead)
    }

    @Test
    fun `failed split persists contiguous bytes for the next load`() = runTest {
        val url = testUrl()
        val partFile = StageStore.partFile(stagingDir, StageStore.keyForUrl(url))
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                if (range == null) {
                    return MockResponse()
                        .setBody(Buffer().write(payload))
                        .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                        .apply { throttleBody(200, 3, TimeUnit.SECONDS) }
                }
                if (!range.endsWith("-")) return MockResponse().setResponseCode(503)
                val start = range.removePrefix("bytes=").removeSuffix("-").toInt()
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes $start-${payload.lastIndex}/${payload.size}")
                    .setBody(Buffer().write(payload, start, payload.size - start))
            }
        }

        val fetcher = testFetcher()
        val failure = runCatching { fetcher.fetch(url) {} }.exceptionOrNull()
        assertTrue(failure is IOException)
        val prefix = partFile.readBytes()
        assertTrue(prefix.size in 1 until payload.size)
        assertArrayEquals(payload.copyOf(prefix.size), prefix)
        val previousRequestCount = server.requestCount
        assertArrayEquals(payload, fetcher.fetch(url) {}.readBytes())
        assertEquals(previousRequestCount + 1, server.requestCount)
    }

    @Test
    fun `read timeout retains partial bytes for subsequent resume`() = runTest {
        val url = testUrl()
        val key = StageStore.keyForUrl(url)
        val partFile = StageStore.partFile(stagingDir, key)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val partialBuffer = Buffer().write(payload, 0, 400)
                return MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Length", payload.size)
                    .setBody(partialBuffer)
                    .setHeader("Accept-Ranges", "none")
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
            }
        }

        val fetcher = testFetcher()
        var failed = false
        try {
            fetcher.fetch(url) {}
        } catch (e: IOException) {
            failed = true
        }

        assertTrue(failed)
        assertTrue(partFile.exists())
        assertTrue(partFile.length() in 1..400)
    }

    @Test
    fun `resume fills only the gap before an already saved tail`() = runTest {
        val url = testUrl()
        val stage = OriginalImageRangeStage(stagingDir, StageStore.keyForUrl(url))
        java.io.RandomAccessFile(stage.file, "rw").use { file ->
            file.write(payload, 0, 200)
            file.seek(500)
            file.write(payload, 500, 500)
        }
        stage.save(
            StageStore.buildManifest(url, etag, null, payload.size.toLong()),
            ParallelRangeTransfer.Offsets(200, 1000),
        )
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse()
                .setResponseCode(206)
                .setHeader("ETag", etag)
                .setHeader("Content-Range", "bytes 200-499/1000")
                .setBody(Buffer().write(payload, 200, 300))
        }

        val file = testFetcher().fetch(url) {}
        assertArrayEquals(payload, file.readBytes())
        assertEquals("bytes=200-499", server.takeRequest().getHeader("Range"))
        assertEquals(1, server.requestCount)
        assertTrue(!stage.file.exists())
    }

    @Test
    fun `canceling a split original checkpoints the tail even when the head is stalled`() = runTest {
        val url = testUrl()
        val original = ByteArray(256 * 1024) { (it % 251).toByte() }
        val midpoint = original.size / 2
        val tailWritten = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.getHeader("Range") == null) {
                    return MockResponse()
                        .setHeader("ETag", etag)
                        .setBody(Buffer().write(original))
                        .setBodyDelay(3, TimeUnit.SECONDS)
                }
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("ETag", etag)
                    .setHeader("Content-Range", "bytes $midpoint-${original.lastIndex}/${original.size}")
                    .setBody(Buffer().write(original, midpoint, midpoint))
            }
        }
        val load = launch {
            testFetcher().fetchWithProgress(url, ImageReadPause()) { progress ->
                if (progress.bytesRead >= midpoint) tailWritten.countDown()
            }
        }
        assertTrue(withContext(Dispatchers.IO) { tailWritten.await(2, TimeUnit.SECONDS) })
        load.cancelAndJoin()

        val stage = OriginalImageRangeStage(stagingDir, StageStore.keyForUrl(url))
        val checkpoint = requireNotNull(stage.read(url))
        assertTrue(checkpoint.offsets.headEnd < midpoint)
        assertEquals(original.size.toLong(), checkpoint.offsets.tailEnd)
        assertArrayEquals(original.copyOfRange(midpoint, original.size), stage.file.readBytes().copyOfRange(midpoint, original.size))
    }

    @Test
    fun `four-way resume keeps all three completed ranges behind a stalled head`() = runTest {
        val url = testUrl()
        val original = ByteArray(1024 * 1024) { (it % 251).toByte() }
        val quarter = original.size / 4
        val otherSlicesWritten = CountDownLatch(1)
        val requested = java.util.concurrent.ConcurrentLinkedQueue<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                if (range == null) {
                    return MockResponse().setHeader("ETag", etag)
                        .setBody(Buffer().write(original)).setBodyDelay(3, TimeUnit.SECONDS)
                }
                requested += range
                val start = range.substringAfter("bytes=").substringBefore('-').toInt()
                val end = range.substringAfter('-').toInt()
                return MockResponse().setResponseCode(206)
                    .setHeader("ETag", etag)
                    .setHeader("Content-Range", "bytes $start-$end/${original.size}")
                    .setBody(Buffer().write(original, start, end - start + 1))
            }
        }
        val fetcher = testFetcher()
        val load = launch {
            fetcher.fetchWithProgress(url, ImageReadPause()) { progress ->
                if (progress.bytesRead >= 3 * quarter) otherSlicesWritten.countDown()
            }
        }
        assertTrue(withContext(Dispatchers.IO) { otherSlicesWritten.await(5, TimeUnit.SECONDS) })
        load.cancelAndJoin()

        val stage = OriginalImageRangeStage(stagingDir, StageStore.keyForUrl(url))
        val checkpoint = requireNotNull(stage.read(url))
        assertEquals(listOf(0L, 2L * quarter, 3L * quarter, 4L * quarter), checkpoint.offsets.sliceEnds)
        requested.clear()
        assertArrayEquals(original, fetcher.fetch(url) {}.readBytes())
        assertEquals(listOf("bytes=0-${quarter - 1}"), requested.toList())
    }
}
