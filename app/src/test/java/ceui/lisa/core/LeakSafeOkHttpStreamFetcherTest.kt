package ceui.lisa.core

import ceui.lisa.http.ImageHostManager
import ceui.pixiv.download.ImageRangeRequestTiming
import ceui.pixiv.progress.DownloadProgress
import ceui.pixiv.progress.ProgressTracker
import com.bumptech.glide.Priority
import com.bumptech.glide.load.data.DataFetcher
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * [LeakSafeOkHttpStreamFetcher] 的行为验证，核心是上游 OkHttpStreamFetcher 的泄漏场景：
 * 响应到达后流被 Glide 引擎暂存（SourceGenerator.dataToCache），随后请求被取消
 * —— 上游没有任何人关闭 body（OkHttp 报 "connection was leaked"），本实现必须在
 * cancel() 里就地关闭。
 */
class LeakSafeOkHttpStreamFetcherTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpClient.Builder().eventListener(ImageRangeRequestTiming.LISTENER).build()
    }

    @After
    fun tearDown() {
        server.shutdown()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    private fun newFetcher(): LeakSafeOkHttpStreamFetcher = LeakSafeOkHttpStreamFetcher(
        client,
        server.url("/img/test.jpg").toString(),
        mapOf("Referer" to "https://app-api.pixiv.net/"),
        // cancel() 现在把关流挪到后台线程；单测用同线程 executor 保持关闭后可立即断言
        Executor { it.run() },
    )

    @Test
    fun `Glide image without etag uses two streams and whole image progress`() {
        val payload = ByteArray(256 * 1024 + 3) { (it % 251).toByte() }
        val ranges = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range") ?: return MockResponse()
                    .setHeader("Accept-Ranges", "bytes")
                    .setBody(Buffer().write(payload))

                ranges.countDown()
                if (!ranges.await(2, TimeUnit.SECONDS)) return MockResponse().setResponseCode(503)
                if (request.getHeader("If-Range") != null) return MockResponse().setResponseCode(412)
                val (start, end) = range.removePrefix("bytes=").split("-").map(String::toInt)
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes $start-$end/${payload.size}")
                    .setBody(Buffer().write(payload, start, end - start + 1))
            }
        }
        val url = server.url("/avatar.jpg").toString()
        val buffers = ImageRangeBufferPool(maxTotalBytes = payload.size)
        val tracker = ProgressTracker()
        val progress = CopyOnWriteArrayList<DownloadProgress>()
        val trackedClient = tracker.install(client.newBuilder()).build()
        val fetcher = LeakSafeOkHttpStreamFetcher(
            trackedClient,
            url,
            emptyMap(),
            rangeBuffers = buffers,
            progressTracker = tracker,
            directConnectProvider = { true },
        )
        val callback = ParkingCallback()
        try {
            tracker.track(url) { progress.add(it) }.use {
                fetcher.loadData(Priority.NORMAL, callback)
                assertTrue(callback.ready.await(5, TimeUnit.SECONDS))
                assertNull(callback.error)
                assertArrayEquals(payload, checkNotNull(callback.stream).readBytes())
                assertNull(buffers.tryAcquire(1))
                assertEquals(2, server.requestCount)
                assertEquals(0L, ranges.count)
                assertTrue(progress.isNotEmpty())
                assertTrue(progress.all { it.contentLength == payload.size.toLong() })
                assertEquals(DownloadProgress(payload.size.toLong(), payload.size.toLong(), true), progress.last())
            }
        } finally {
            fetcher.cleanup()
            checkNotNull(buffers.tryAcquire(payload.size.toLong())).close()
        }
    }

    @Test
    fun `Glide server ignoring ranges continues the original response`() {
        val payload = ByteArray(320 * 1024) { (it % 251).toByte() }
        val wholeRequests = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.getHeader("Range") == null) wholeRequests.incrementAndGet()
                return MockResponse().setHeader("ETag", "\"thumbnail-v1\"").setBody(Buffer().write(payload))
            }
        }
        val buffers = ImageRangeBufferPool(maxTotalBytes = payload.size)
        val fetcher = LeakSafeOkHttpStreamFetcher(
            client,
            server.url("/thumbnail.jpg").toString(),
            emptyMap(),
            rangeBuffers = buffers,
            directConnectProvider = { true },
        )
        val callback = ParkingCallback()
        try {
            fetcher.loadData(Priority.NORMAL, callback)
            assertTrue(callback.ready.await(5, TimeUnit.SECONDS))
            assertNull(callback.error)
            assertArrayEquals(payload, checkNotNull(callback.stream).readBytes())
            assertEquals(1, wholeRequests.get())
            assertEquals(2, server.requestCount)
        } finally {
            fetcher.cleanup()
            checkNotNull(buffers.tryAcquire(payload.size.toLong())).close()
        }
    }

    @Test
    fun `cancelling Glide ranges releases the buffer without retrying`() {
        val requests = CountDownLatch(1)
        val payload = ByteArray(256 * 1024)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.getHeader("Range") == null) {
                    return MockResponse().setHeader("ETag", "\"v1\"").setBody(Buffer().write(payload))
                }
                requests.countDown()
                return MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
            }
        }
        val buffers = ImageRangeBufferPool(maxTotalBytes = payload.size)
        val fetcher = LeakSafeOkHttpStreamFetcher(
            client,
            server.url("/avatar.jpg").toString(),
            emptyMap(),
            rangeBuffers = buffers,
            directConnectProvider = { true },
        )
        val callback = ParkingCallback()
        try {
            fetcher.loadData(Priority.NORMAL, callback)
            assertTrue(requests.await(5, TimeUnit.SECONDS))
            fetcher.cancel()

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            var available = buffers.tryAcquire(payload.size.toLong())
            while (available == null && System.nanoTime() < deadline) {
                Thread.sleep(10)
                available = buffers.tryAcquire(payload.size.toLong())
            }
            checkNotNull(available).close()
            assertEquals(2, server.requestCount)
            assertEquals(1L, callback.ready.count)
        } finally {
            fetcher.cleanup()
        }
    }

    @Test
    fun `image beyond the memory budget keeps its original response`() {
        val payload = ByteArray(384 * 1024) { (it % 251).toByte() }
        server.enqueue(MockResponse().setHeader("ETag", "\"budget-test\"").setBody(Buffer().write(payload)))
        val fetcher = LeakSafeOkHttpStreamFetcher(
            client,
            server.url("/preview.jpg").toString(),
            emptyMap(),
            rangeBuffers = ImageRangeBufferPool(maxImageBytes = 128 * 1024),
        )
        val callback = ParkingCallback()
        try {
            fetcher.loadData(Priority.NORMAL, callback)
            assertTrue(callback.ready.await(5, TimeUnit.SECONDS))
            assertNull(callback.error)
            assertArrayEquals(payload, checkNotNull(callback.stream).readBytes())
            assertEquals(1, server.requestCount)
        } finally {
            fetcher.cleanup()
        }
    }

    @Test
    fun `backup GET wins stalled headers and still starts the second slice`() {
        val payload = ByteArray(256 * 1024) { (it % 251).toByte() }
        val half = payload.size / 2
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.enqueue(MockResponse().setBody(Buffer().write(payload)))
        server.enqueue(
            MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes $half-${payload.lastIndex}/${payload.size}")
                .setBody(Buffer().write(payload, half, half)),
        )

        val fetcher = LeakSafeOkHttpStreamFetcher(
            client,
            server.url("/slow-headers.jpg").toString(),
            emptyMap(),
            rangeBuffers = ImageRangeBufferPool(),
            directConnectProvider = { true },
        )
        val callback = ParkingCallback()
        try {
            fetcher.loadData(Priority.NORMAL, callback)
            assertTrue(callback.ready.await(5, TimeUnit.SECONDS))
            assertNull(callback.error)
            assertArrayEquals(payload, checkNotNull(callback.stream).readBytes())
            assertEquals(3, server.requestCount)
            assertNull(server.takeRequest().getHeader("Range"))
            assertNull(server.takeRequest().getHeader("Range"))
            assertEquals("bytes=$half-${payload.lastIndex}", server.takeRequest().getHeader("Range"))
        } finally {
            fetcher.cleanup()
        }
    }

    @Test
    fun `PIXIV fast small image finishes on the original stream`() {
        val payload = ByteArray(16 * 1024) { (it % 251).toByte() }
        for (direct in listOf(true, false)) {
            server.enqueue(MockResponse().setBody(Buffer().write(payload)))
            ImageHostManager.setMode(ImageHostManager.Mode.PIXIV)
            val fetcher = LeakSafeOkHttpStreamFetcher(
                client,
                server.url("/pixiv-fast-$direct.jpg").toString(),
                emptyMap(),
                rangeBuffers = ImageRangeBufferPool(),
                directConnectProvider = { direct },
            )
            val callback = ParkingCallback()
            val before = server.requestCount
            try {
                fetcher.loadData(Priority.NORMAL, callback)
                assertTrue(callback.ready.await(5, TimeUnit.SECONDS))
                assertNull(callback.error)
                assertArrayEquals(payload, checkNotNull(callback.stream).readBytes())
                assertEquals(before + 1, server.requestCount)
            } finally {
                fetcher.cleanup()
            }
        }
    }

    @Test
    fun `non-direct medium Glide image finishes on the original stream when fast`() {
        val payload = ByteArray(512 * 1024) { (it % 251).toByte() }
        server.enqueue(MockResponse().setBody(Buffer().write(payload)))
        val fetcher = LeakSafeOkHttpStreamFetcher(
            client,
            server.url("/proxy-medium-fast.jpg").toString(),
            emptyMap(),
            rangeBuffers = ImageRangeBufferPool(),
            directConnectProvider = { false },
        )
        val callback = ParkingCallback()
        try {
            fetcher.loadData(Priority.NORMAL, callback)
            assertTrue(callback.ready.await(5, TimeUnit.SECONDS))
            assertNull(callback.error)
            assertArrayEquals(payload, checkNotNull(callback.stream).readBytes())
            assertEquals(1, server.requestCount)
        } finally {
            fetcher.cleanup()
        }
    }

    @Test
    fun `non-direct slow medium Glide image wakes the standby range`() {
        val payload = ByteArray(320 * 1024) { (it % 251).toByte() }
        val half = payload.size / 2
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range") ?: return MockResponse()
                    .setBody(Buffer().write(payload))
                    .throttleBody(16 * 1024, 150, TimeUnit.MILLISECONDS)
                val (start, end) = range.removePrefix("bytes=").split("-").map(String::toInt)
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes $start-$end/${payload.size}")
                    .setBody(Buffer().write(payload, start, end - start + 1))
            }
        }
        val fetcher = LeakSafeOkHttpStreamFetcher(
            client,
            server.url("/proxy-medium-slow.jpg").toString(),
            emptyMap(),
            rangeBuffers = ImageRangeBufferPool(),
            directConnectProvider = { false },
        )
        val callback = ParkingCallback()
        try {
            fetcher.loadData(Priority.NORMAL, callback)
            assertTrue(callback.ready.await(8, TimeUnit.SECONDS))
            assertNull(callback.error)
            assertArrayEquals(payload, checkNotNull(callback.stream).readBytes())
            assertEquals(2, server.requestCount)
            assertNull(server.takeRequest().getHeader("Range"))
            assertEquals("bytes=$half-${payload.lastIndex}", server.takeRequest().getHeader("Range"))
        } finally {
            fetcher.cleanup()
        }
    }

    @Test
    fun `PIXIV_CF fast small image finishes on the original stream`() {
        val payload = ByteArray(16 * 1024) { (it % 251).toByte() }
        server.enqueue(MockResponse().setBody(Buffer().write(payload)))
        ImageHostManager.setMode(ImageHostManager.Mode.PIXIV_CF)
        val fetcher = LeakSafeOkHttpStreamFetcher(
            client,
            server.url("/cf-fast.jpg").toString(),
            emptyMap(),
            rangeBuffers = ImageRangeBufferPool(),
        )
        val callback = ParkingCallback()
        try {
            fetcher.loadData(Priority.NORMAL, callback)
            assertTrue(callback.ready.await(5, TimeUnit.SECONDS))
            assertNull(callback.error)
            assertArrayEquals(payload, checkNotNull(callback.stream).readBytes())
            assertEquals(1, server.requestCount)
        } finally {
            ImageHostManager.setMode(ImageHostManager.Mode.PIXIV)
            fetcher.cleanup()
        }
    }

    @Test
    fun `PIXIV_CF small image with a fast head requests the tail after a read timeout`() {
        val payload = ByteArray(16 * 1024) { (it % 251).toByte() }
        val split = payload.size / 2
        val originalAtNs = AtomicLong()
        val rangeAtNs = AtomicLong()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.getHeader("Range") == null) {
                    originalAtNs.set(System.nanoTime())
                    return MockResponse()
                        .setBody(Buffer().write(payload))
                        .throttleBody(split.toLong(), 3, TimeUnit.SECONDS)
                }
                rangeAtNs.set(System.nanoTime())
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes $split-${payload.lastIndex}/${payload.size}")
                    .setBody(Buffer().write(payload, split, split))
            }
        }
        ImageHostManager.setMode(ImageHostManager.Mode.PIXIV_CF)
        val fetcher = LeakSafeOkHttpStreamFetcher(
            client.newBuilder().readTimeout(2, TimeUnit.SECONDS).build(),
            server.url("/cf-tail-stall.jpg").toString(),
            emptyMap(),
            rangeBuffers = ImageRangeBufferPool(),
        )
        val callback = ParkingCallback()
        try {
            fetcher.loadData(Priority.NORMAL, callback)
            assertTrue(callback.ready.await(5, TimeUnit.SECONDS))
            assertNull(callback.error)
            assertArrayEquals(payload, checkNotNull(callback.stream).readBytes())
            assertEquals(2, server.requestCount)
            assertNull(server.takeRequest().getHeader("Range"))
            assertEquals("bytes=$split-${payload.lastIndex}", server.takeRequest().getHeader("Range"))
            assertTrue(rangeAtNs.get() - originalAtNs.get() >= TimeUnit.SECONDS.toNanos(2))
        } finally {
            ImageHostManager.setMode(ImageHostManager.Mode.PIXIV)
            fetcher.cleanup()
        }
    }

    @Test
    fun `PIXIV_CF slow head wakes the standby range`() {
        val payload = ByteArray(16 * 1024) { (it % 251).toByte() }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range") ?: return MockResponse()
                    .setBody(Buffer().write(payload))
                    .throttleBody(1024, 150, TimeUnit.MILLISECONDS)
                val (start, end) = range.removePrefix("bytes=").split("-").map(String::toInt)
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes $start-$end/${payload.size}")
                    .setBody(Buffer().write(payload, start, end - start + 1))
            }
        }
        ImageHostManager.setMode(ImageHostManager.Mode.PIXIV_CF)
        val fetcher = LeakSafeOkHttpStreamFetcher(
            client,
            server.url("/cf-slow.jpg").toString(),
            emptyMap(),
            rangeBuffers = ImageRangeBufferPool(),
        )
        val callback = ParkingCallback()
        try {
            fetcher.loadData(Priority.NORMAL, callback)
            assertTrue(callback.ready.await(8, TimeUnit.SECONDS))
            assertNull(callback.error)
            assertArrayEquals(payload, checkNotNull(callback.stream).readBytes())
            assertEquals(2, server.requestCount)
            assertNull(server.takeRequest().getHeader("Range"))
            assertEquals("bytes=8192-16383", server.takeRequest().getHeader("Range"))
        } finally {
            ImageHostManager.setMode(ImageHostManager.Mode.PIXIV)
            fetcher.cleanup()
        }
    }

    @Test
    fun `slow body slice is allowed to finish within the client read timeout`() {
        val payload = ByteArray(256 * 1024) { (it % 251).toByte() }
        val half = payload.size / 2
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                    ?: return MockResponse().setBody(Buffer().write(payload))
                val start = range.removePrefix("bytes=").substringBefore("-").toInt()
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes $start-${payload.lastIndex}/${payload.size}")
                    .setBody(Buffer().write(payload, start, payload.size - start))
                    .apply {
                        if (start == half) throttleBody(64 * 1024, 1_500, TimeUnit.MILLISECONDS)
                    }
            }
        }

        val fetcher = LeakSafeOkHttpStreamFetcher(
            client,
            server.url("/slow-body.jpg").toString(),
            emptyMap(),
            rangeBuffers = ImageRangeBufferPool(),
            directConnectProvider = { true },
        )
        val callback = ParkingCallback()
        try {
            fetcher.loadData(Priority.NORMAL, callback)
            assertTrue(callback.ready.await(8, TimeUnit.SECONDS))
            assertNull(callback.error)
            assertArrayEquals(payload, checkNotNull(callback.stream).readBytes())
            assertEquals(2, server.requestCount)
            assertNull(server.takeRequest().getHeader("Range"))
            assertEquals("bytes=$half-${payload.lastIndex}", server.takeRequest().getHeader("Range"))
        } finally {
            fetcher.cleanup()
        }
    }

    @Test
    fun `header hedge does not fire before primary request headers are sent`() {
        val payload = ByteArray(256 * 1024) { (it % 251).toByte() }
        val half = payload.size / 2
        server.enqueue(MockResponse().setBody(Buffer().write(payload)))
        server.enqueue(
            MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes $half-${payload.lastIndex}/${payload.size}")
                .setBody(Buffer().write(payload, half, half)),
        )
        val slowSetupClient = client.newBuilder().addNetworkInterceptor { chain ->
            if (chain.request().header("Range") == null) Thread.sleep(1_750)
            chain.proceed(chain.request())
        }.build()
        val fetcher = LeakSafeOkHttpStreamFetcher(
            slowSetupClient,
            server.url("/slow-primary-setup.jpg").toString(),
            emptyMap(),
            rangeBuffers = ImageRangeBufferPool(),
            directConnectProvider = { true },
        )
        val callback = ParkingCallback()
        try {
            fetcher.loadData(Priority.NORMAL, callback)
            assertTrue(callback.ready.await(5, TimeUnit.SECONDS))
            assertNull(callback.error)
            assertArrayEquals(payload, checkNotNull(callback.stream).readBytes())
            assertEquals(2, server.requestCount)
            assertNull(server.takeRequest().getHeader("Range"))
            assertEquals("bytes=$half-${payload.lastIndex}", server.takeRequest().getHeader("Range"))
        } finally {
            fetcher.cleanup()
        }
    }

    @Test
    fun `range header deadline does not include time before the request is sent`() {
        val payload = ByteArray(256 * 1024) { (it % 251).toByte() }
        val half = payload.size / 2
        server.enqueue(MockResponse().setBody(Buffer().write(payload)))
        server.enqueue(
            MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes $half-${payload.lastIndex}/${payload.size}")
                .setBody(Buffer().write(payload, half, half)),
        )
        val slowSetupClient = client.newBuilder().addNetworkInterceptor { chain ->
            if (chain.request().header("Range") != null) Thread.sleep(1_750)
            chain.proceed(chain.request())
        }.build()
        val fetcher = LeakSafeOkHttpStreamFetcher(
            slowSetupClient,
            server.url("/slow-setup.jpg").toString(),
            emptyMap(),
            rangeBuffers = ImageRangeBufferPool(),
            directConnectProvider = { true },
        )
        val callback = ParkingCallback()
        try {
            fetcher.loadData(Priority.NORMAL, callback)
            assertTrue(callback.ready.await(5, TimeUnit.SECONDS))
            assertNull(callback.error)
            assertArrayEquals(payload, checkNotNull(callback.stream).readBytes())
            assertEquals(2, server.requestCount)
        } finally {
            fetcher.cleanup()
        }
    }

    @Test
    fun `closed original fills only the missing prefix`() {
        val payload = ByteArray(256 * 1024) { (it % 251).toByte() }
        val half = payload.size / 2
        val tailRange = "bytes=$half-${payload.lastIndex}"
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.getHeader("Range")) {
                null -> MockResponse()
                    .setBody(Buffer().write(payload, 0, 4096))
                    .setHeader("Content-Length", payload.size)
                    .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
                tailRange -> MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes $half-${payload.lastIndex}/${payload.size}")
                    .setBody(Buffer().write(payload, half, half))
                else -> {
                    val start = request.getHeader("Range")?.removePrefix("bytes=")?.substringBefore("-")?.toIntOrNull()
                    if (start == null || start !in 0 until half) {
                        MockResponse().setResponseCode(400)
                    } else {
                        MockResponse().setResponseCode(206)
                            .setHeader("Content-Range", "bytes $start-${half - 1}/${payload.size}")
                            .setBody(Buffer().write(payload, start, half - start))
                    }
                }
            }
        }
        val fetcher = LeakSafeOkHttpStreamFetcher(
            client,
            server.url("/closed-prefix.jpg").toString(),
            emptyMap(),
            rangeBuffers = ImageRangeBufferPool(),
            directConnectProvider = { true },
        )
        val callback = ParkingCallback()
        try {
            fetcher.loadData(Priority.NORMAL, callback)
            assertTrue(callback.ready.await(5, TimeUnit.SECONDS))
            assertNull(callback.error)
            assertArrayEquals(payload, checkNotNull(callback.stream).readBytes())
            assertEquals(3, server.requestCount)
            assertNull(server.takeRequest().getHeader("Range"))
            assertEquals(tailRange, server.takeRequest().getHeader("Range"))
            val gap = checkNotNull(server.takeRequest().getHeader("Range"))
            assertTrue(gap.endsWith("-${half - 1}"))
            assertTrue(gap.removePrefix("bytes=").substringBefore("-").toInt() in 0 until half)
        } finally {
            fetcher.cleanup()
        }
    }

    /** 模拟 SourceGenerator：拿到流只暂存不消费（dataToCache 的 park 行为）。 */
    private class ParkingCallback : DataFetcher.DataCallback<InputStream> {
        val ready = CountDownLatch(1)
        var stream: InputStream? = null
        var error: Exception? = null

        override fun onDataReady(data: InputStream?) {
            stream = data
            ready.countDown()
        }

        override fun onLoadFailed(e: Exception) {
            error = e
            ready.countDown()
        }
    }

    @Test
    fun `正常加载 - 送达的流可读出完整 body 且带请求头`() {
        server.enqueue(MockResponse().setBody("hello pixiv"))
        val fetcher = newFetcher()
        val callback = ParkingCallback()

        fetcher.loadData(Priority.NORMAL, callback)
        assertTrue(callback.ready.await(5, TimeUnit.SECONDS))

        assertNull(callback.error)
        val bytes = checkNotNull(callback.stream).readBytes()
        assertEquals("hello pixiv", String(bytes))
        assertEquals("https://app-api.pixiv.net/", server.takeRequest().getHeader("Referer"))
        fetcher.cleanup()
    }

    /**
     * 泄漏复现场景：响应已到达、流被引擎暂存，随后 cancel。
     * 上游实现此时无人关 body（连接被 GC 后 OkHttp 报 leak），
     * 本实现必须在 cancel() 里关闭 —— 关闭后的流再读直接抛异常。
     */
    @Test
    fun `响应到达后取消 - body 被关闭不泄漏连接`() {
        server.enqueue(MockResponse().setBody("0123456789"))
        val fetcher = newFetcher()
        val callback = ParkingCallback()

        fetcher.loadData(Priority.NORMAL, callback)
        assertTrue(callback.ready.await(5, TimeUnit.SECONDS))
        val stream = checkNotNull(callback.stream)

        // 引擎视角：数据 park 在 dataToCache，还没人读 —— 此刻请求被 clear
        fetcher.cancel()

        val readAfterCancel = runCatching { stream.read() }
        assertTrue(
            "cancel 后流必须已被关闭（读取应抛异常），否则连接泄漏",
            readAfterCancel.isFailure,
        )
    }

    /**
     * 回归 NetworkOnMainThreadException：cancel() 关 OkHttp body 会读/写 socket，必须挪出调用线程
     * （生产里 cancel() 由 Glide.clear() 在主线程触发）。这里用「只捕获不执行」的 executor 验证
     * cancel() 没有在调用线程同步关流，且任务真正跑起来后流才被关闭。
     */
    @Test
    fun `取消时关流交给 executor - 不在调用线程同步关闭`() {
        server.enqueue(MockResponse().setBody("0123456789"))
        var pending: Runnable? = null
        val fetcher = LeakSafeOkHttpStreamFetcher(
            client,
            server.url("/img/test.jpg").toString(),
            emptyMap(),
            Executor { pending = it },
        )
        val callback = ParkingCallback()

        fetcher.loadData(Priority.NORMAL, callback)
        assertTrue(callback.ready.await(5, TimeUnit.SECONDS))
        val stream = checkNotNull(callback.stream)

        fetcher.cancel()
        // 关流（会读/写 socket 的 drain）被提交给 executor 而非在调用线程同步执行 —— 这就是不碰
        // 主线程网络守卫的保证。（不用 stream.read() 反证「尚未关闭」：cancel() 里的 call.cancel()
        // 是先行的非阻塞 socket close，小 body 未缓存时读本就会失败，与关流是否已执行无关。）
        assertNotNull("cancel() 必须把关流提交给 executor，不能在调用线程同步关闭", pending)

        // 后台任务真正执行后，流被关闭
        pending!!.run()
        assertTrue("关流任务执行后流应已关闭", runCatching { stream.read() }.isFailure)
    }

    /**
     * 回归「Unbalanced enter/exit」崩溃：引擎在另一线程读同一条流写盘缓存的同时 cancel()，
     * 关流的 drain（Util.discard → skipAll → read）与正在进行的 read 撞上同一条 okio source 的
     * AsyncTimeout。修复前 [LeakSafeOkHttpStreamFetcher.closeLocked] 不吞这个 IllegalStateException，
     * 它会从 cancel()（生产里在后台 cleanupExecutor 线程）逃逸直接崩掉进程。
     * 用同线程 executor 让 cancel() 在本测试线程同步关流，直接断言它不抛出。
     */
    @Test
    fun `取消撞上引擎正在读同一条流 - 关流 drain 不抛崩溃`() {
        repeat(30) { round ->
            server.enqueue(
                MockResponse()
                    // 够大：一次读不完，读会阻塞在节流的 socket read 上（AsyncTimeout entered）
                    .setBody("x".repeat(64 * 1024))
                    .throttleBody(4 * 1024, 5, TimeUnit.MILLISECONDS),
            )
            val fetcher = LeakSafeOkHttpStreamFetcher(
                client,
                server.url("/img/test.jpg").toString(),
                emptyMap(),
                // 同线程关流：closeLocked 的异常若没吞，会直接在本测试线程抛出
                Executor { it.run() },
            )
            val callback = ParkingCallback()
            fetcher.loadData(Priority.NORMAL, callback)
            assertTrue(callback.ready.await(5, TimeUnit.SECONDS))
            val stream = checkNotNull(callback.stream)

            // 引擎视角：另一线程持续读流写盘缓存
            val reading = CountDownLatch(1)
            val reader = Thread {
                val buf = ByteArray(8 * 1024)
                reading.countDown()
                try {
                    while (stream.read(buf) != -1) { /* 写盘缓存：持续读到 socket 阻塞 */ }
                } catch (_: Throwable) {
                    // cancel() 关掉 socket 后读会抛，属预期
                }
            }
            reader.start()
            assertTrue(reading.await(5, TimeUnit.SECONDS))
            Thread.sleep(15) // 让 read 真正进入阻塞的 socket read

            val thrown = runCatching {
                fetcher.cancel() // 修复前：这里抛 IllegalStateException("Unbalanced enter/exit")
            }.exceptionOrNull()
            // 无论断言成败都收好 reader，别把孤儿线程/半开连接漏进下一个用例
            reader.interrupt()
            reader.join(5_000)
            if (thrown != null) {
                fail("第 $round 轮 cancel() 不应抛出（关流 drain 撞并发读）：${thrown.stackTraceToString()}")
            }
        }
    }

    /**
     * 回归 okio SegmentPool 被写坏（线上 AIOOBE：okio checkOffsetAndCount / AsyncTimeout.write，
     * 连尚未入池的新连接 createTunnel 都会中招）：cancel() 的后台关流 drain 与引擎的 read 同时操作
     * 同一个 okio Buffer，同一 Segment 被两次回收进全局池。交出去的流必须让读与关互斥 ——
     * 这里用会探测重入的 delegate 直接断言关流不会与进行中的 read 交叠，且关后再读抛 IOException。
     */
    @Test
    fun `交出去的流 - 关流等进行中的 read 退出且关后读抛 IOException`() {
        val inRead = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        var overlapped = false
        var reading = false
        val delegate = object : InputStream() {
            override fun read(): Int {
                reading = true
                inRead.countDown()
                releaseRead.await(5, TimeUnit.SECONDS)
                reading = false
                return 'x'.code
            }

            override fun close() {
                if (reading) overlapped = true
            }
        }
        val stream = LeakSafeOkHttpStreamFetcher.ReadCloseExclusiveInputStream(delegate)

        val reader = Thread { stream.read() }
        reader.start()
        assertTrue(inRead.await(5, TimeUnit.SECONDS))
        val closer = Thread { stream.close() }
        closer.start()
        Thread.sleep(50) // 给 closer 抢在 read 退出前闯进 delegate.close() 的机会
        releaseRead.countDown()
        reader.join(5_000)
        closer.join(5_000)

        assertTrue("关流不能与进行中的 read 交叠操作同一条 okio source", !overlapped)
        assertTrue(runCatching { stream.read() }.exceptionOrNull() is java.io.IOException)
    }

    @Test
    fun `响应到达后正常 cleanup - 幂等且不影响 cancel 再次关闭`() {
        server.enqueue(MockResponse().setBody("abc"))
        val fetcher = newFetcher()
        val callback = ParkingCallback()

        fetcher.loadData(Priority.NORMAL, callback)
        assertTrue(callback.ready.await(5, TimeUnit.SECONDS))
        checkNotNull(callback.stream).readBytes()

        // cleanup / cancel 以任意顺序重复调用都不该抛异常
        fetcher.cleanup()
        fetcher.cancel()
        fetcher.cleanup()
    }

    @Test
    fun `请求中途取消 - 以失败上报且不挂起`() {
        // 不 enqueue 响应：MockWebServer 挂住请求，模拟慢网络下的取消
        val fetcher = newFetcher()
        val callback = ParkingCallback()

        fetcher.loadData(Priority.NORMAL, callback)
        fetcher.cancel()

        assertTrue(callback.ready.await(5, TimeUnit.SECONDS))
        assertNull(callback.stream)
        assertNotNull(callback.error)
    }

    @Test
    fun `HTTP 错误码 - 按失败上报`() {
        server.enqueue(MockResponse().setResponseCode(404).setBody("not found"))
        val fetcher = newFetcher()
        val callback = ParkingCallback()

        fetcher.loadData(Priority.NORMAL, callback)
        assertTrue(callback.ready.await(5, TimeUnit.SECONDS))

        assertNull(callback.stream)
        assertNotNull(callback.error)
        fetcher.cleanup()
    }

    @Test
    fun `GlideFirstPartyMediaRouter 只将 pixshaft 域名切到标准 TLS 客户端`() {
        val defaultHits = mutableListOf<String>()
        val firstPartyHits = mutableListOf<String>()
        val dummyCallFactory: (MutableList<String>) -> okhttp3.Call.Factory = { bucket ->
            okhttp3.Call.Factory { req ->
                bucket += req.url.host
                client.newCall(req)
            }
        }
        val router = GlideFirstPartyMediaRouter(
            defaultClient = dummyCallFactory(defaultHits),
            firstPartyClient = dummyCallFactory(firstPartyHits),
        )

        listOf(
            "https://api.pixshaft.com/pixshaft-private/users/1/a.jpg",
            "https://media.pixshaft.com/users/1/a.jpg",
            "https://pixshaft.com/artlists/59",
            "https://i.pximg.net/img-master/img.jpg",
            "https://evilpixshaft.com/a.jpg",
        ).forEach { url ->
            router.newCall(okhttp3.Request.Builder().url(url).build())
        }

        assertEquals(
            listOf("api.pixshaft.com", "media.pixshaft.com", "pixshaft.com"),
            firstPartyHits,
        )
        assertEquals(
            listOf("i.pximg.net", "evilpixshaft.com"),
            defaultHits,
        )
    }

    @Test
    fun `ImageHeaderHedgeCall 取消时若主请求已读超时且备用请求挂起则立即失败不死锁`() {
        val primaryFailed = CountDownLatch(1)
        val pause = ceui.pixiv.imageloader.ImageReadPause().apply { setPaused(true) }
        val request = okhttp3.Request.Builder()
            .url("https://i.pximg.net/img-original/hedge-cancel.jpg")
            .tag(ceui.pixiv.imageloader.ImageReadPause::class.java, pause)
            .build()
        val failingPrimary = object : okhttp3.Call {
            private var canceled = false
            override fun request() = request
            override fun execute() = throw java.net.SocketTimeoutException("primary timeout")
            override fun enqueue(responseCallback: okhttp3.Callback) {
                responseCallback.onFailure(this, java.net.SocketTimeoutException("primary timeout"))
                primaryFailed.countDown()
            }
            override fun cancel() {
                canceled = true
            }
            override fun isExecuted() = true
            override fun isCanceled() = canceled
            override fun timeout() = okio.Timeout.NONE
            override fun clone() = this
        }
        val factory = okhttp3.Call.Factory { error("backup call should not start while paused") }
        val hedge = ceui.pixiv.download.ImageHeaderHedgeCall(factory, request, failingPrimary)
        val failed = CountDownLatch(1)
        var capturedError: IOException? = null
        hedge.enqueue(
            object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: IOException) {
                    capturedError = e
                    failed.countDown()
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    response.close()
                }
            },
        )
        assertTrue(primaryFailed.await(2, TimeUnit.SECONDS))
        hedge.cancel()
        assertTrue(failed.await(2, TimeUnit.SECONDS))
        assertNotNull(capturedError)
    }
}
