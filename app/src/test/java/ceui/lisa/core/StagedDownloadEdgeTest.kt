package ceui.lisa.core

import ceui.pixiv.download.ParallelRangeTransfer
import ceui.pixiv.download.StageStore
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StagedDownloadEdgeTest {
    @get:Rule
    val files = TemporaryFolder()

    private val url = "https://i.pximg.net/img-original/sample.jpg"
    private val modified = "Mon, 21 Dec 2026 12:00:00 GMT"
    private val manifest = StageStore.buildManifest(url, "\"v1\"", modified, 10L, "104.16.0.1")

    @Test
    fun `alternate response must prove it contains the exact remaining bytes`() {
        response().use { assertTrue(StagedDownloadEdge.matchesResume(it, manifest, 5L)) }
        response(code = 200).use { assertFalse(StagedDownloadEdge.matchesResume(it, manifest, 5L)) }
        response(range = "bytes 4-9/10").use { assertFalse(StagedDownloadEdge.matchesResume(it, manifest, 5L)) }
        response(range = "bytes 5-9/11").use { assertFalse(StagedDownloadEdge.matchesResume(it, manifest, 5L)) }
        response(etag = "\"v2\"").use { assertFalse(StagedDownloadEdge.matchesResume(it, manifest, 5L)) }
        response(encoding = "gzip").use { assertFalse(StagedDownloadEdge.matchesResume(it, manifest, 5L)) }
        response(bytes = 4).use { assertFalse(StagedDownloadEdge.matchesResume(it, manifest, 5L)) }
    }

    @Test
    fun `Last-Modified can validate recovery when only a weak ETag was received`() {
        val dated = StageStore.buildManifest(url, "W/\"v1\"", modified, 10L, "104.16.0.1")
        response(etag = "\"v2\"").use { assertTrue(StagedDownloadEdge.matchesResume(it, dated, 5L)) }
        response(lastModified = "different").use { assertFalse(StagedDownloadEdge.matchesResume(it, dated, 5L)) }
        val weakOnly = StageStore.buildManifest(url, "W/\"v1\"", null, 10L, "104.16.0.1")
        response(etag = "W/\"v1\"").use { assertFalse(StagedDownloadEdge.matchesResume(it, weakOnly, 5L)) }
    }

    @Test
    fun `a timed out four-way download resumes only its missing slice`() = runBlocking {
        val image = ByteArray(1024 * 1024) { (it % 251).toByte() }
        val requests = ConcurrentLinkedQueue<String>()
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val range = request.getHeader("Range")
                    if (range == null) {
                        return MockResponse().setBody(Buffer().write(image)).setBodyDelay(3, TimeUnit.SECONDS)
                    }
                    requests.add(range)
                    val start = range.substringAfter("bytes=").substringBefore('-').toInt()
                    val end = range.substringAfter('-').toInt()
                    return MockResponse().setResponseCode(206)
                        .setHeader("Content-Range", "bytes $start-$end/${image.size}")
                        .setHeader("ETag", "\"v1\"")
                        .setBody(Buffer().write(image, start, end - start + 1))
                }
            }
            val client = OkHttpClient.Builder().readTimeout(1, TimeUnit.SECONDS).build()
            val request = Request.Builder().url(server.url("/img-original/sample.jpg")).build()
            val call = client.newCall(request)
            val output = files.newFile()
            val transfer = ParallelRangeTransfer(client, image.size.toLong(), 0L, "\"v1\"", 0L)
            val failure = call.execute().use { response ->
                runCatching { transfer.writeDownload(call, response, output) { _, _ -> } }.exceptionOrNull()
            }
            val quarter = image.size / 4
            assertTrue(failure is SocketTimeoutException)
            assertEquals(3, requests.size)
            assertEquals(3L * quarter, transfer.offsets.receivedBytes(image.size.toLong()))
            requests.clear()
            transfer.downloadSlices(request, output, transfer.offsets) { _, _ -> }
            assertEquals(listOf("bytes=0-${quarter - 1}"), requests.toList())
            assertArrayEquals(image, output.readBytes())
        }
    }

    @Test
    fun `resumeSlices clears stale range checkpoint when server rejects the range`() {
        val image = ByteArray(256 * 1024) { (it % 251).toByte() }
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(image)))
            val client = OkHttpClient.Builder().readTimeout(2, TimeUnit.SECONDS).build()
            val stageDir = files.newFolder("staging")
            val key = StageStore.keyForUrl(url)
            val stageFile = StageStore.partFile(stageDir, key)
            val metaFile = StageStore.metaFile(stageDir, key)
            val rangeStage = ceui.pixiv.imageloader.OriginalImageRangeStage(stageDir, key)
            java.io.RandomAccessFile(rangeStage.file, "rw").use { file ->
                file.seek(image.size / 2L)
                file.write(image, image.size / 2, image.size / 2)
            }
            rangeStage.save(
                StageStore.buildManifest(url, "\"v1\"", modified, image.size.toLong()),
                ParallelRangeTransfer.Offsets(0L, image.size.toLong()),
            )
            assertTrue(rangeStage.file.isFile)

            val edge = StagedDownloadEdge(client)
            val request = Request.Builder().url(server.url("/img-original/sample.jpg")).build()
            val resumed = edge.resumeSlices(request, url, stageFile, metaFile, retry = false) { _, _ -> }

            assertEquals(-1L, resumed)
            assertFalse(rangeStage.file.exists())
            assertEquals(null, rangeStage.read(url))
        }
    }

    @Test
    fun `execute allows fresh 200 response from a different edge when resuming`() {
        val image = ByteArray(1024) { (it % 251).toByte() }
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(image)))
            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val routed = chain.request().newBuilder()
                        .tag(
                            ceui.lisa.http.CronetInterceptor.ImageEdgeAffinity::class.java,
                            ceui.lisa.http.CronetInterceptor.ImageEdgeAffinity("104.16.0.2"),
                        )
                        .build()
                    chain.proceed(routed)
                }
                .build()
            val edge = StagedDownloadEdge(client)
            val request = Request.Builder()
                .url(server.url("/img-original/sample.jpg"))
                .header("Range", "bytes=5-")
                .build()
            val resp = edge.execute(request, manifest, offset = 5L, retry = false) { false }
            resp!!.use {
                assertEquals(200, it.code)
                assertEquals("104.16.0.2", StagedDownloadEdge.responseIp(it))
            }
        }
    }

    @Test
    fun `execute rejects unvalidated 206 response from a different edge with InvalidImageRange`() {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes 5-9/10")
                    .setHeader("ETag", "\"v2\"")
                    .setBody("01234"),
            )
            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val routed = chain.request().newBuilder()
                        .tag(
                            ceui.lisa.http.CronetInterceptor.ImageEdgeAffinity::class.java,
                            ceui.lisa.http.CronetInterceptor.ImageEdgeAffinity("104.16.0.2"),
                        )
                        .build()
                    chain.proceed(routed)
                }
                .build()
            val edge = StagedDownloadEdge(client)
            val request = Request.Builder()
                .url(server.url("/img-original/sample.jpg"))
                .header("Range", "bytes=5-")
                .build()
            val error = runCatching {
                edge.execute(request, manifest, offset = 5L, retry = false) { false }
            }.exceptionOrNull()
            assertTrue(error is ParallelRangeTransfer.InvalidImageRange)
        }
    }

    @Test
    fun `startSlices clears range checkpoint when a later slice is rejected`() {
        val image = ByteArray(1024 * 1024) { (it % 251).toByte() }
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val range = request.getHeader("Range")
                    return if (range == null) {
                        MockResponse()
                            .setResponseCode(200)
                            .setHeader("Accept-Ranges", "bytes")
                            .setHeader("ETag", "\"v1\"")
                            .setBody(Buffer().write(image))
                    } else {
                        MockResponse().setResponseCode(200).setBody(Buffer().write(image))
                    }
                }
            }
            val client = OkHttpClient.Builder()
                .readTimeout(2, TimeUnit.SECONDS)
                .addInterceptor { chain ->
                    val routed = chain.request().newBuilder()
                        .tag(
                            ceui.lisa.http.CronetInterceptor.ImageEdgeAffinity::class.java,
                            ceui.lisa.http.CronetInterceptor.ImageEdgeAffinity("104.16.0.1"),
                        )
                        .build()
                    chain.proceed(routed)
                }
                .build()
            val stageDir = files.newFolder("staging-start")
            val key = StageStore.keyForUrl(url)
            val stageFile = StageStore.partFile(stageDir, key)
            val metaFile = StageStore.metaFile(stageDir, key)
            val rangeStage = ceui.pixiv.imageloader.OriginalImageRangeStage(stageDir, key)
            val edge = StagedDownloadEdge(client)
            val request = Request.Builder().url(server.url("/img-original/sample.jpg")).build()
            val initialResponse = edge.execute(request, null, offset = 0L, retry = false) { false }!!
            val error = initialResponse.use { resp ->
                runCatching {
                    edge.startSlices(resp, url, stageFile, metaFile) { _, _ -> }
                }.exceptionOrNull()
            }
            assertTrue(error is ParallelRangeTransfer.InvalidImageRange)
            assertFalse(rangeStage.file.exists())
            assertEquals(null, rangeStage.read(url))
        }
    }

    private fun response(
        code: Int = 206,
        range: String = "bytes 5-9/10",
        etag: String = "\"v1\"",
        lastModified: String = modified,
        encoding: String = "identity",
        bytes: Int = 5,
    ): Response = Response.Builder()
        .request(Request.Builder().url(url).build())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("test")
        .header("Content-Range", range)
        .header("ETag", etag)
        .header("Last-Modified", lastModified)
        .header("Content-Encoding", encoding)
        .body(ByteArray(bytes).toResponseBody())
        .build()
}
