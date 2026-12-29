package ceui.lisa.http

import ceui.lisa.activities.Shaft
import ceui.lisa.utils.Settings
import ceui.pixiv.download.ImageHeaderHedgeCall
import ceui.pixiv.imageloader.ImageReadPause
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandlerFactory
import java.nio.ByteBuffer
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.chromium.net.CronetEngine
import org.chromium.net.CronetException
import org.chromium.net.NetworkException
import org.chromium.net.UploadDataProvider
import org.chromium.net.UrlRequest
import org.chromium.net.UrlResponseInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class CronetEdgeRouterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `image urls stay on one edge and different images use different edges`() {
        val edges = listOf("104.18.0.1", "104.18.0.2", "104.18.0.3")
        val urls = (1..12).map { "https://i.pximg.net/$it.jpg" }
        val initial = urls.map { CronetEdgeRouter.imageEdgeForUrl(it, edges) }
        assertEquals(edges.toSet(), initial.toSet())
        assertEquals(initial, urls.map { CronetEdgeRouter.imageEdgeForUrl(it, edges) })
    }

    @Test
    fun `consecutive image header timeouts switch edge and cool it for new images only`() = withCloudflareImages {
        val original = "104.18.0.1"
        val backup = "104.18.0.2"
        val now = AtomicLong()
        val slow = FakeCronetEngine(original, responseHeadersDelayMs = 4_000)
        val fast = FakeCronetEngine(backup)
        val router = newTestRouter(
            candidates = listOf(original, backup),
            clockMs = now::get,
            discoveredIpProvider = { original },
            isImageLoadingRouter = true,
            imageRecordProvider = { CfDiscoveredEdges(null, 0L, original, 0L, listOf(backup)) },
            engineCreator = { ip, _ -> if (ip == original) slow else fast },
        )
        val client = OkHttpClient.Builder().addInterceptor(CronetInterceptor(router)).build()
        val url = (1..10).map { "https://i.pximg.net/$it.jpg" }.first {
            CronetEdgeRouter.imageEdgeForUrl(it, listOf(original, backup)) == original
        }
        val request = Request.Builder().url(url).build()
        repeat(3) {
            client.newCall(request).execute().use { response ->
                assertEquals(backup, response.request.tag(CronetInterceptor.ImageEdgeAffinity::class.java)?.ip)
            }
        }
        assertEquals(2, slow.requestCount.get())
        assertEquals(3, fast.requestCount.get())
        assertEquals(original, router.getActiveEdgeIp())
        assertNull(router.selectImageEdge(url))
        assertEquals(backup, router.selectImageEdge(url, avoidCooledImageEdges = true))
        now.set(30_000L)
        assertNull(router.selectImageEdge(url, avoidCooledImageEdges = true))
    }

    @Test
    fun `image range reuses original edge after active edge switches`() = withCloudflareImages {
        val original = "104.18.0.1"
        val next = "104.18.0.2"
        val engines = mutableListOf<String>()
        val router = newTestRouter(
            candidates = listOf(original, next),
            isImageLoadingRouter = true,
            engineCreator = { ip, _ -> FakeCronetEngine(ip).also { engines += ip } },
        )
        val client = OkHttpClient.Builder().addInterceptor(CronetInterceptor(router)).build()
        val request = Request.Builder().url("https://i.pximg.net/test.jpg").build()
        val originalRequest = client.newCall(request).execute().use {
            assertEquals(original, it.request.tag(CronetInterceptor.ImageEdgeAffinity::class.java)?.ip)
            it.request
        }
        assertTrue(router.forceEdgeIpForTest(next))
        val range = originalRequest.newBuilder().header("Range", "bytes=16-31").build()
        client.newCall(range).execute().use {
            assertEquals(original, it.request.tag(CronetInterceptor.ImageEdgeAffinity::class.java)?.ip)
        }
        assertEquals(next, router.getActiveEdgeIp())
        assertEquals(listOf(original, next, original), engines)
    }

    @Test
    fun `stored discovery is used at startup and manual preference wins after refresh`() {
        var discovered: String? = "104.18.0.1"
        var manual: String? = null
        val legacy = "104.18.0.2"
        val router = newTestRouter(
            store = InMemoryIpStore(legacy),
            userPreferredIpProvider = { manual },
            discoveredIpProvider = { discovered },
        )
        val initial = requireNotNull(router.acquireActiveEngine())
        try {
            assertEquals("104.18.0.1", initial.edgeIp)
            discovered = "104.18.0.3"
            router.syncUserPreferredEdge()
            val replacement = requireNotNull(router.acquireActiveEngine())
            try {
                assertEquals(discovered, replacement.edgeIp)
                assertEquals("104.18.0.1", initial.edgeIp)
            } finally {
                replacement.release()
            }
            manual = "104.18.0.4"
            router.syncUserPreferredEdge()
            assertEquals(manual, router.getActiveEdgeIp())
            manual = null
            discovered = null
            router.syncUserPreferredEdge()
            assertEquals(legacy, router.getActiveEdgeIp())
        } finally {
            initial.release()
        }
    }

    @Test
    fun `Cronet ALPN defaults to auto and each explicit mode accepts its protocol`() {
        assertEquals(CronetAlpnMode.AUTO, CronetAlpnMode.fromId(Settings().cronetAlpnMode))
        assertEquals(CronetAlpnMode.AUTO, CronetAlpnMode.fromId(null))
        assertEquals(CronetAlpnMode.AUTO, CronetAlpnMode.fromId("unknown"))
        for ((mode, expectedProtocol) in listOf(
            CronetAlpnMode.AUTO to Protocol.HTTP_2,
            CronetAlpnMode.HTTP_1_1 to Protocol.HTTP_1_1,
            CronetAlpnMode.H2 to Protocol.HTTP_2,
            CronetAlpnMode.H3 to Protocol.QUIC,
        )) {
            val protocol = if (mode == CronetAlpnMode.AUTO) "h2" else mode.id
            val engine = FakeCronetEngine("104.18.42.239", protocol = protocol)
            val client = OkHttpClient.Builder().addInterceptor(CronetInterceptor(engine, mode)).build()
            val request = Request.Builder().url("https://app-api.pixiv.net/check").build()
            client.newCall(request).execute().use { response ->
                assertEquals(expectedProtocol, response.protocol)
            }
        }
    }

    @Test
    fun `strict H3 rejects TCP before reading API or image bodies`() {
        withCloudflareImages {
            for (url in listOf("https://app-api.pixiv.net/check", "https://i.pximg.net/image.jpg")) {
                for (protocol in listOf("h2", "http/1.1")) {
                    val engine = FakeCronetEngine("104.18.42.239", protocol = protocol)
                    val client = OkHttpClient.Builder()
                        .addInterceptor(CronetInterceptor(engine, CronetAlpnMode.H3))
                        .build()
                    val request = Request.Builder().url(url).build()
                    val failure = runCatching { client.newCall(request).execute().close() }.exceptionOrNull()
                    assertTrue(failure is IOException)
                    assertTrue(failure!!.message.orEmpty().contains("requires h3, negotiated $protocol"))
                    assertEquals(0, engine.readCount.get())
                }
            }
        }
    }

    @Test
    fun `Cronet image prefetches before the consumer reads and enforces its read timeout`() {
        withCloudflareImages {
            val engine = FakeCronetEngine("104.18.42.239", responseBody = "image", stallAfterFirstRead = true)
            val client = OkHttpClient.Builder()
                .addInterceptor(CronetInterceptor(engine))
                .readTimeout(250, TimeUnit.MILLISECONDS)
                .build()
            val request = Request.Builder().url("https://i.pximg.net/image.jpg").build()
            client.newCall(request).execute().use { response ->
                assertTrue(engine.secondRead.await(2, TimeUnit.SECONDS))
                val body = checkNotNull(response.body).byteStream()
                val bytes = ByteArray(5)
                assertEquals(bytes.size, body.read(bytes))
                assertEquals("image", String(bytes))
                assertEquals(2, engine.readCount.get())
                assertTrue(runCatching { body.read() }.exceptionOrNull() is SocketTimeoutException)
                assertTrue(engine.canceled.await(2, TimeUnit.SECONDS))
            }
        }
    }

    @Test
    fun `Cronet image read log defaults off while recording the request summary`() {
        withCloudflareImages {
            val engine = FakeCronetEngine("104.18.42.239", responseBody = "image")
            val client = OkHttpClient.Builder().addInterceptor(CronetInterceptor(engine)).build()
            val request = Request.Builder().url("https://i.pximg.net/quiet-test.jpg").build()
            client.newCall(request).execute().use { response ->
                assertEquals("image", response.body?.string())
            }
            assertTrue(ShadowLog.getLogsForTag("PixivImageCronetRead").isEmpty())
            assertTrue(engine.bodyCompleted.await(2, TimeUnit.SECONDS))
            assertTrue(ShadowLog.getLogsForTag("CronetInterceptor").any { it.msg.contains("GET /quiet-test.jpg 200") })
        }
    }

    @Test
    fun `original image stalls identify GET and Range without verbose read logs`() = withCloudflareImages {
        val edge = "104.18.0.1"
        val router = newTestRouter(
            candidates = listOf(edge),
            engineCreator = { ip, _ -> FakeCronetEngine(ip, responseBody = "image", stallAfterFirstRead = true) },
        )
        val client = OkHttpClient.Builder().addInterceptor(CronetInterceptor(router)).build()
        val original = Request.Builder().url("https://i.pximg.net/img-original/stall-summary.png").build()
        val range = original.newBuilder().header("Range", "bytes=32-63").build()
        client.newCall(original).execute().use {
            client.newCall(range).execute().use {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
                fun summaries() = ShadowLog.getLogsForTag("PixivImageBodyStall").map { it.msg }
                    .filter { "path=/img-original/stall-summary.png" in it && "edgeInFlight=2" in it }
                while (summaries().size < 2 && System.nanoTime() < deadline) Thread.sleep(25)
                val logs = summaries()
                assertTrue(logs.toString(), logs.any { "event=waiting" in it && "method=GET" in it })
                assertTrue(logs.toString(), logs.any { "event=waiting" in it && "method=Range range=bytes=32-63" in it })
                assertTrue(logs.toString(), logs.any { "receivedBytes=5" in it && "sinceDataMs=-" !in it })
                assertTrue(logs.toString(), logs.any { "receivedBytes=0" in it && "sinceDataMs=-" in it })
                assertTrue(ShadowLog.getLogsForTag("PixivImageCronetRead").isEmpty())
            }
        }
    }

    @Test
    fun `Cronet image prefetches to EOF before the consumer reads and logs each callback`() {
        withCloudflareImages {
            Shaft.sSettings.isCronetImageReadLogEnabled = true
            val payload = "01234".repeat(20_000)
            val engine = FakeCronetEngine("104.18.42.239", responseBody = payload)
            val client = OkHttpClient.Builder().addInterceptor(CronetInterceptor(engine)).build()
            val request = Request.Builder()
                .url("https://i.pximg.net/prefetch-test.jpg")
                .header("Range", "bytes=0-99999")
                .build()
            client.newCall(request).execute().use { response ->
                assertTrue(engine.bodyCompleted.await(2, TimeUnit.SECONDS))
                val body = response.body as CronetInterceptor.StreamingImageBody
                assertFalse(body.pausePrefetchAt(50_000))
                assertEquals(payload, body.string())

                val logs = ShadowLog.getLogsForTag("PixivImageCronetRead").map { it.msg }
                val headers = logs.single { it.contains("path=/prefetch-test.jpg") }
                assertTrue(headers.contains("range=bytes=0-99999"))
                val stream = headers.substringBefore(' ')
                val events = logs.filter { it.startsWith("$stream ") }
                assertEquals(
                    listOf("headers", "read", "data", "read", "data", "read", "data", "read", "data", "read", "eof"),
                    events.map { it.substringAfter("event=").substringBefore(' ') },
                )
                val times = events.map { it.substringAfter("atNs=").substringBefore(' ').toLong() }
                assertEquals(times.sorted(), times)
                assertTrue(events.last().contains("receivedBytes=100000"))
            }
        }
    }

    @Test
    fun `Cronet original prefetch pauses at the split point and resumes on fallback`() {
        withCloudflareImages {
            val firstReadAllowed = CountDownLatch(1)
            val payload = "01234".repeat(20_000)
            val split = 48 * 1024L
            val engine = FakeCronetEngine(
                "104.18.42.239",
                responseBody = payload,
                beforeRead = { count ->
                    if (count == 1) assertTrue(firstReadAllowed.await(2, TimeUnit.SECONDS))
                },
            )
            val client = OkHttpClient.Builder().addInterceptor(CronetInterceptor(engine)).build()
            val request = Request.Builder().url("https://i.pximg.net/split-test.jpg").build()
            client.newCall(request).execute().use { response ->
                val body = response.body as CronetInterceptor.StreamingImageBody
                assertTrue(body.pausePrefetchAt(split))
                firstReadAllowed.countDown()
                val source = body.source()
                assertEquals(payload.substring(0, split.toInt()), String(source.readByteArray(split)))
                assertFalse(engine.thirdRead.await(200, TimeUnit.MILLISECONDS))
                body.resumePrefetch()
                assertEquals(payload.substring(split.toInt()), source.readUtf8())
            }
        }
    }

    @Test
    fun `AUTO mode startup clears broken_alternative_services for both API and image storage dirs`() {
        val apiDir = tempFolder.newFolder("cronet-api-active")
        val imageDir = tempFolder.newFolder("cronet-image-active")
        val prefsJson = """{"net":{"http_server_properties":{"broken_alternative_services":[{"host":"i.pximg.net"}]}}}"""
        val apiPrefs = File(apiDir, "prefs/local_prefs.json").apply {
            parentFile!!.mkdirs()
            writeText(prefsJson)
        }
        val imagePrefs = File(imageDir, "prefs/local_prefs.json").apply {
            parentFile!!.mkdirs()
            writeText(prefsJson)
        }

        CronetEdgeRouter.clearBrokenAlternativeServicesIfNeeded(apiDir, CronetAlpnMode.AUTO)
        CronetEdgeRouter.clearBrokenAlternativeServicesIfNeeded(imageDir, CronetAlpnMode.AUTO)

        assertFalse(apiPrefs.readText().contains("broken_alternative_services"))
        assertFalse(imagePrefs.readText().contains("broken_alternative_services"))
    }

    @Test
    fun `syncUserPreferredEdge retires cached image engines when locking manual preferred edge`() {
        var manual: String? = null
        val created = mutableMapOf<String, FakeCronetEngine>()
        val router = newTestRouter(
            candidates = listOf("104.18.0.1", "104.18.0.2"),
            userPreferredIpProvider = { manual },
            isImageLoadingRouter = true,
            engineCreator = { ip, _ -> FakeCronetEngine(ip).also { created[ip] = it } },
        )
        router.acquireActiveEngine()!!.release()
        router.acquireImageEngine("104.18.0.2")!!.release()
        router.acquireImageEngine("104.18.0.3")!!.release()
        assertFalse(created.getValue("104.18.0.2").shutdownCalled.get())
        assertFalse(created.getValue("104.18.0.3").shutdownCalled.get())

        manual = "104.18.0.9"
        router.syncUserPreferredEdge()

        assertEquals("104.18.0.9", router.getActiveEdgeIp())
        assertTrue(created.getValue("104.18.0.1").shutdownCalled.get())
        assertTrue(created.getValue("104.18.0.2").shutdownCalled.get())
        assertTrue(created.getValue("104.18.0.3").shutdownCalled.get())
    }

    @Test
    fun `applyEchConfig rotates initialized image router and its cached image engines`() {
        val freshConfig = CronetEchConfigStore.seedBytes().copyOf().also { it[6] = 0x51 }
        val native = FakeEchNativeBridge()
        val coordinator = newEchCoordinator(native)
        val apiEngines = mutableListOf<FakeCronetEngine>()
        val imageEngines = mutableListOf<FakeCronetEngine>()
        val imageRouter = newTestRouter(
            candidates = listOf("104.18.0.10", "104.18.0.11"),
            echCoordinator = coordinator,
            isImageLoadingRouter = true,
            engineCreator = { ip, _ -> FakeCronetEngine(ip).also { imageEngines += it } },
        )
        val apiRouter = newTestRouter(
            candidates = listOf("104.18.42.239"),
            echCoordinator = coordinator,
            engineCreator = { ip, _ -> FakeCronetEngine(ip).also { apiEngines += it } },
            imageRouterFactory = { imageRouter },
        )
        apiRouter.acquireActiveEngine()!!.release()
        val img = apiRouter.imageLoadingRouter()
        img.acquireActiveEngine()!!.release()
        img.acquireImageEngine("104.18.0.11")!!.release()
        assertEquals(1, apiEngines.size)
        assertEquals(2, imageEngines.size)

        val res = apiRouter.applyEchConfig(freshConfig)
        assertTrue(res?.applied == true)
        assertTrue(apiEngines[0].shutdownCalled.get())
        assertEquals(2, apiEngines.size)
        assertTrue(imageEngines[0].shutdownCalled.get())
        assertTrue(imageEngines[1].shutdownCalled.get())
        assertEquals(3, imageEngines.size)
    }

    @Test
    fun `paused Cronet stream resumes reading when unpaused under active throttle`() {
        withCloudflareImages {
            val payload = "01234567".repeat(8 * 1024)
            val pause = ImageReadPause()
            val throttle = ceui.pixiv.imageloader.OriginalImageThrottle(clockMs = { 10_000L })
            throttle.update("viewport", viewport = true, loading = true)
            throttle.update("background", viewport = false, loading = true)
            pause.attachThrottle("background", throttle)
            val firstChunkDelivered = CountDownLatch(1)
            val engine = FakeCronetEngine(
                "104.18.42.239",
                responseBody = payload,
                beforeRead = { count ->
                    if (count == 1) {
                        pause.setPaused(true)
                        firstChunkDelivered.countDown()
                    }
                },
            )
            val client = OkHttpClient.Builder()
                .addInterceptor(CronetInterceptor(engine))
                .readTimeout(2, TimeUnit.SECONDS)
                .build()
            val request = Request.Builder()
                .url("https://i.pximg.net/img-original/paused-then-throttled.jpg")
                .tag(ImageReadPause::class.java, pause)
                .build()
            client.newCall(request).execute().use { response ->
                assertTrue(firstChunkDelivered.await(2, TimeUnit.SECONDS))
                val body = checkNotNull(response.body)
                val firstChunk = ByteArray(16 * 1024)
                val input = body.byteStream()
                var read = 0
                while (read < firstChunk.size) {
                    val n = input.read(firstChunk, read, firstChunk.size - read)
                    assertTrue(n > 0)
                    read += n
                }
                // Unpause while still throttled: awaitChunk must kick readIfNeeded() again.
                pause.setPaused(false)
                assertTrue(pause.isThrottled())
                val next = ByteArray(1024)
                assertTrue(input.read(next) > 0)
            }
        }
    }

    @Test
    fun `paused original does not issue another Cronet read until the same response resumes`() {
        withCloudflareImages {
            val allowFirstRead = CountDownLatch(1)
            val reading = CountDownLatch(1)
            val payload = "01234".repeat(20_000)
            val engine = FakeCronetEngine(
                "104.18.42.239",
                responseBody = payload,
                beforeRead = { count ->
                    if (count == 1) {
                        reading.countDown()
                        assertTrue(allowFirstRead.await(2, TimeUnit.SECONDS))
                    }
                },
            )
            val client = OkHttpClient.Builder().addInterceptor(CronetInterceptor(engine)).build()
            val pause = ImageReadPause()
            val request = Request.Builder()
                .url("https://i.pximg.net/page-pause-test.jpg")
                .tag(ImageReadPause::class.java, pause)
                .build()
            client.newCall(request).execute().use { response ->
                assertTrue(reading.await(2, TimeUnit.SECONDS))
                pause.setPaused(true)
                allowFirstRead.countDown()
                assertFalse(engine.secondRead.await(150, TimeUnit.MILLISECONDS))
                assertFalse(engine.canceled.await(20, TimeUnit.MILLISECONDS))
                pause.setPaused(false)
                assertEquals(payload, response.body?.string())
            }
        }
    }

    @Test
    fun `canceling a Cronet image call wakes a blocked body read`() {
        withCloudflareImages {
            val engine = FakeCronetEngine("104.18.42.239", responseBody = "image", stallAfterFirstRead = true)
            val client = OkHttpClient.Builder().addInterceptor(CronetInterceptor(engine)).build()
            val call = client.newCall(Request.Builder().url("https://i.pximg.net/image.jpg").build())
            val reader = Executors.newSingleThreadExecutor()
            try {
                call.execute().use { response ->
                    val body = checkNotNull(response.body).byteStream()
                    val bytes = ByteArray(5)
                    assertEquals(bytes.size, body.read(bytes))
                    assertEquals("image", String(bytes))
                    val result = reader.submit<Throwable?> { runCatching { body.read() }.exceptionOrNull() }
                    assertTrue(engine.secondRead.await(2, TimeUnit.SECONDS))
                    call.cancel()
                    assertEquals("Canceled", result.get(2, TimeUnit.SECONDS)?.message)
                    assertTrue(engine.canceled.await(2, TimeUnit.SECONDS))
                }
            } finally {
                reader.shutdownNow()
            }
        }
    }

    @Test(timeout = 8_000)
    fun `Cronet dispatch does not start the primary header hedge`() {
        withCloudflareImages {
            val payload = "01234".repeat(15_000)
            val engine = FakeCronetEngine("104.18.42.239", responseBody = payload, responseHeadersDelayMs = 1_750)
            val client = OkHttpClient.Builder().addInterceptor(CronetInterceptor(engine)).build()
            val request = Request.Builder().url("https://i.pximg.net/image.jpg").build()
            ImageHeaderHedgeCall(client, request).execute().use { response ->
                assertEquals(200, response.code)
                assertEquals(1, engine.requestCount.get())
                assertEquals(payload, response.body?.string())
            }
        }
    }

    private fun withCloudflareImages(test: () -> Unit) {
        val previous = ImageHostManager.getMode()
        val previousSettings = Shaft.sSettings
        ImageHostManager.setMode(ImageHostManager.Mode.PIXIV_CF)
        Shaft.sSettings = Settings()
        try {
            test()
        } finally {
            Shaft.sSettings = previousSettings
            ImageHostManager.setMode(previous)
        }
    }

    @Test
    fun `public ipv4 validator rejects private fake-ip reserved and malformed inputs`() {
        assertTrue(CronetEdgeRouter.isValidPublicIpv4("104.18.42.239"))
        assertTrue(CronetEdgeRouter.isValidPublicIpv4("172.64.145.17"))
        assertTrue(CronetEdgeRouter.isValidPublicIpv4("162.159.0.1"))
        assertTrue(CronetEdgeRouter.isValidPublicIpv4("188.114.96.1"))

        assertFalse(CronetEdgeRouter.isValidPublicIpv4("127.0.0.1"))
        assertFalse(CronetEdgeRouter.isValidPublicIpv4("10.0.0.1"))
        assertFalse(CronetEdgeRouter.isValidPublicIpv4("172.16.0.1"))
        assertFalse(CronetEdgeRouter.isValidPublicIpv4("172.31.255.255"))
        assertFalse(CronetEdgeRouter.isValidPublicIpv4("192.168.1.1"))
        assertFalse(CronetEdgeRouter.isValidPublicIpv4("198.18.0.1")) // fake-ip
        assertFalse(CronetEdgeRouter.isValidPublicIpv4("198.19.255.254")) // fake-ip
        assertFalse(CronetEdgeRouter.isValidPublicIpv4("100.64.0.1")) // CGNAT
        assertFalse(CronetEdgeRouter.isValidPublicIpv4("169.254.1.1"))
        assertFalse(CronetEdgeRouter.isValidPublicIpv4("192.0.2.1")) // TEST-NET-1
        assertFalse(CronetEdgeRouter.isValidPublicIpv4("224.0.0.1"))
        assertFalse(CronetEdgeRouter.isValidPublicIpv4("0.0.0.0"))
        assertFalse(CronetEdgeRouter.isValidPublicIpv4("104.18.42.239, MAP evil.com 1.1.1.1"))
        assertFalse(CronetEdgeRouter.isValidPublicIpv4("2001:db8::1"))
        assertFalse(CronetEdgeRouter.isValidPublicIpv4("01.2.3.4"))
        assertFalse(CronetEdgeRouter.isValidPublicIpv4(null))
    }

    @Test
    fun `candidate builder deduplicates filters invalid ips and moves failed ip last`() {
        val list = CronetEdgeRouter.buildCandidateList(
            dohIps = listOf("198.18.0.2", "104.18.42.239", "162.159.1.2"),
            defaultIps = listOf("104.18.42.239", "172.64.145.17", "104.16.100.1"),
            deprioritizedIp = "104.18.42.239",
        )
        assertEquals(
            listOf("162.159.1.2", "172.64.145.17", "104.16.100.1", "104.18.42.239"),
            list,
        )
    }

    @Test
    fun `pickBestAttempt prefers quic 200 over h2 200 over waf 403 and faster latency`() {
        val attempts = listOf(
            CronetEdgeRouter.ProbeAttempt("104.18.0.1", null, null, 50, "timeout"),
            CronetEdgeRouter.ProbeAttempt("104.16.100.1", 403, "h3", 40),
            CronetEdgeRouter.ProbeAttempt("172.64.145.17", 200, "h2", 30),
            CronetEdgeRouter.ProbeAttempt("162.159.0.1", 200, "h3", 120),
            CronetEdgeRouter.ProbeAttempt("188.114.96.1", 200, "h3-29", 80),
        )
        val best = CronetEdgeRouter.pickBestAttempt(attempts)
        assertEquals("188.114.96.1", best?.ip)

        val noQuicBest = CronetEdgeRouter.pickBestAttempt(attempts.take(3))
        assertEquals("172.64.145.17", noQuicBest?.ip)

        val onlyWafBest = CronetEdgeRouter.pickBestAttempt(attempts.take(2))
        assertEquals("104.16.100.1", onlyWafBest?.ip)

        assertNull(CronetEdgeRouter.pickBestAttempt(attempts.take(1)))
    }

    @Test
    fun `consecutive failures reach threshold switch edge persist ip and reset on success`() {
        val now = AtomicLong(100_000L)
        val store = InMemoryIpStore()
        val probes = AtomicInteger(0)
        val createdEngines = mutableListOf<FakeCronetEngine>()

        val router = newTestRouter(
            clockMs = { now.get() },
            store = store,
            candidates = listOf("104.18.42.239", "172.64.145.17", "104.16.100.1"),
            engineCreator = { ip, _ -> FakeCronetEngine(ip).also { createdEngines += it } },
            prober = { ip, _, _ ->
                probes.incrementAndGet()
                if (ip == "172.64.145.17") {
                    CronetEdgeRouter.ProbeAttempt(ip, 200, "h3", 45)
                } else {
                    CronetEdgeRouter.ProbeAttempt(ip, null, null, 200, "timed out")
                }
            },
        )

        val h1 = router.acquireActiveEngine()!!
        assertEquals("104.18.42.239", h1.edgeIp)
        h1.release()

        // 第一次失败不触发切换
        val firstFail = router.onTransportFailure("104.18.42.239")
        assertFalse(firstFail.shouldRetryIdempotent)
        assertEquals("104.18.42.239", router.getActiveEdgeIp())
        assertEquals(0, probes.get())

        // 中间成功一次会清零连续失败计数
        router.onRequestSucceeded("104.18.42.239", usedTcp = false)
        assertFalse(router.onTransportFailure("104.18.42.239").shouldRetryIdempotent)
        assertEquals(0, probes.get())

        // 第二次连续失败触发探活并切到 172.64.145.17
        val secondFail = router.onTransportFailure("104.18.42.239")
        assertTrue(secondFail.shouldRetryIdempotent)
        assertEquals("172.64.145.17", secondFail.activeIp)
        assertEquals("172.64.145.17", router.getActiveEdgeIp())
        assertEquals("172.64.145.17", store.savedIp)
        assertTrue(createdEngines.first().shutdownCalled.get())
    }

    @Test
    fun `concurrent transport failures share one single-flight probe`() {
        val probeStarts = AtomicInteger(0)
        val probeGate = CountDownLatch(1)
        val router = newTestRouter(
            failureThreshold = 1,
            candidates = listOf("104.18.42.239", "172.64.145.17"),
            prober = { ip, _, _ ->
                if (ip == "172.64.145.17") {
                    probeStarts.incrementAndGet()
                    probeGate.await(2, TimeUnit.SECONDS)
                    CronetEdgeRouter.ProbeAttempt(ip, 200, "h3", 30)
                } else {
                    CronetEdgeRouter.ProbeAttempt(ip, null, null, 30, "fail")
                }
            },
        )
        router.acquireActiveEngine()!!.release()

        val callerPool = Executors.newFixedThreadPool(4)
        try {
            val ready = CountDownLatch(4)
            val start = CountDownLatch(1)
            val futures = (0 until 4).map {
                callerPool.submit<CronetEdgeRouter.FailoverOutcome> {
                    ready.countDown()
                    start.await(2, TimeUnit.SECONDS)
                    router.onTransportFailure("104.18.42.239")
                }
            }
            assertTrue(ready.await(2, TimeUnit.SECONDS))
            start.countDown()
            Thread.sleep(100)
            probeGate.countDown()

            val outcomes = futures.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, probeStarts.get())
            assertTrue(outcomes.all { it.shouldRetryIdempotent && it.activeIp == "172.64.145.17" })
        } finally {
            callerPool.shutdownNow()
        }
    }

    @Test
    fun `all-failed cooldown blocks repeated scans until elapsed network changed or forced`() {
        val now = AtomicLong(10_000L)
        val probeCalls = AtomicInteger(0)
        val shouldSucceed = AtomicBoolean(false)

        val router = newTestRouter(
            clockMs = { now.get() },
            failureThreshold = 1,
            allFailedCooldownMs = 60_000L,
            candidates = listOf("104.18.42.239", "172.64.145.17"),
            prober = { ip, _, _ ->
                probeCalls.incrementAndGet()
                if (shouldSucceed.get() && ip == "172.64.145.17") {
                    CronetEdgeRouter.ProbeAttempt(ip, 200, "h3", 25)
                } else {
                    CronetEdgeRouter.ProbeAttempt(ip, null, null, 50, "timeout")
                }
            },
        )
        router.acquireActiveEngine()!!.release()

        // 首次全挂 → 进入 60s 冷却
        val fail1 = router.onTransportFailure("104.18.42.239")
        assertFalse(fail1.shouldRetryIdempotent)
        val countAfterFirst = probeCalls.get()
        assertTrue(countAfterFirst >= 1)

        // 冷却期内不再重复探活
        now.addAndGet(15_000L)
        val fail2 = router.onTransportFailure("104.18.42.239")
        assertFalse(fail2.shouldRetryIdempotent)
        assertEquals(countAfterFirst, probeCalls.get())

        // 强制探活（网络诊断页）绕过冷却并成功切节点
        shouldSucceed.set(true)
        val forced = router.probeAndSwitch(force = true)
        assertTrue(forced.switched)
        assertEquals("172.64.145.17", forced.selectedIp)
        assertEquals("172.64.145.17", router.getActiveEdgeIp())

        // 切节点后的 30s 切换冷却期可由 onNetworkChanged() 立即重置
        router.onNetworkChanged()
        shouldSucceed.set(false)
        val afterNetChange = router.onTransportFailure("172.64.145.17")
        assertNotNull(afterNetChange.probeOutcome)
    }

    @Test
    fun `retired engine waits for in-flight requests and allocates separate storage slot`() {
        val rootDir = tempFolder.newFolder("cronet")
        val allocator = CronetEdgeRouter.DirectoryStorageAllocator(rootDir)
        val created = mutableListOf<Pair<FakeCronetEngine, File?>>()

        val router = newTestRouter(
            storageAllocator = allocator,
            failureThreshold = 1,
            candidates = listOf("104.18.42.239", "172.64.145.17"),
            engineCreator = { ip, dir ->
                FakeCronetEngine(ip).also { created += it to dir }
            },
            prober = { ip, _, _ ->
                if (ip == "172.64.145.17") {
                    CronetEdgeRouter.ProbeAttempt(ip, 200, "h3", 20)
                } else {
                    CronetEdgeRouter.ProbeAttempt(ip, null, null, 20, "fail")
                }
            },
        )

        // 模拟一个在途请求握着旧引擎不放
        val inFlightOld = router.acquireActiveEngine()!!
        val oldEngine = created[0].first
        val oldDir = created[0].second!!
        assertEquals("active", oldDir.name)

        // 触发切换到新边缘 IP：旧目录仍在占用，新引擎必须分配隔离槽位且旧引擎尚未 shutdown
        val outcome = router.probeAndSwitch(force = true)
        assertTrue(outcome.switched)
        assertEquals(2, created.size)
        val newDir = created[1].second!!
        assertNotEquals(oldDir.absolutePath, newDir.absolutePath)
        assertTrue(newDir.name.startsWith("slot_"))
        assertFalse(oldEngine.shutdownCalled.get())

        // 最后一个在途请求释放后，旧引擎立即 shutdown 并归还 active 目录
        inFlightOld.release()
        assertTrue(oldEngine.shutdownCalled.get())
    }

    @Test
    fun `interceptor retries idempotent GET once after failover but never auto-retries POST`() {
        val goodEdgeTotalRequests = AtomicInteger(0)
        val router = newTestRouter(
            failureThreshold = 1,
            candidates = listOf("104.18.42.239", "172.64.145.17"),
            engineCreator = { ip, _ ->
                FakeCronetEngine(
                    edgeIp = ip,
                    failWith = if (ip == "104.18.42.239") {
                        fakeNetworkException(NetworkException.ERROR_QUIC_PROTOCOL_FAILED)
                    } else {
                        null
                    },
                    responseBody = """{"ok":true,"edge":"$ip"}""",
                    onRequestStart = if (ip == "172.64.145.17") {
                        { goodEdgeTotalRequests.incrementAndGet() }
                    } else {
                        null
                    },
                )
            },
            prober = { ip, _, _ ->
                if (ip == "172.64.145.17") {
                    CronetEdgeRouter.ProbeAttempt(ip, 200, "h3", 15)
                } else {
                    CronetEdgeRouter.ProbeAttempt(ip, null, null, 15, "quic failed")
                }
            },
        )

        val client = OkHttpClient.Builder()
            .addInterceptor(CronetInterceptor(router))
            .build()

        // 1) GET 请求失败 → 触发探活切到 172.64.145.17 → 自动重试 1 次并成功返回 QUIC 响应
        client.newCall(
            Request.Builder().url("https://app-api.pixiv.net/v1/walkthrough/illusts").get().build(),
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals(Protocol.QUIC, resp.protocol)
            assertTrue(resp.body!!.string().contains("172.64.145.17"))
        }
        assertEquals(1, goodEdgeTotalRequests.get())

        // 2) 重置到故障节点再发 POST：触发切换，但绝不自动重发非幂等 POST
        router.forceEdgeIpForTest("104.18.42.239")
        var postThrew = false
        try {
            client.newCall(
                Request.Builder()
                    .url("https://app-api.pixiv.net/v2/illust/bookmark/add")
                    .post("illust_id=1".toRequestBody())
                    .build(),
            ).execute().close()
        } catch (_: IOException) {
            postThrew = true
        }
        assertTrue(postThrew)
        assertEquals("172.64.145.17", router.getActiveEdgeIp())
        assertEquals(1, goodEdgeTotalRequests.get())
    }

    @Test
    fun `http 403 response does not trigger failover and resets failure count`() {
        val probeCalls = AtomicInteger(0)
        val router = newTestRouter(
            failureThreshold = 2,
            candidates = listOf("104.18.42.239", "172.64.145.17"),
            engineCreator = { ip, _ ->
                FakeCronetEngine(edgeIp = ip, statusCode = 403, responseBody = "Forbidden")
            },
            prober = { ip, _, _ ->
                probeCalls.incrementAndGet()
                CronetEdgeRouter.ProbeAttempt(ip, 200, "h3", 10)
            },
        )
        val client = OkHttpClient.Builder()
            .addInterceptor(CronetInterceptor(router))
            .build()

        // 先累计 1 次传输失败
        router.acquireActiveEngine()!!.release()
        router.onTransportFailure("104.18.42.239")

        // 收到 403 业务响应：说明边缘节点可达，不触发探活且清零连续失败计数
        client.newCall(
            Request.Builder().url("https://comic.pixiv.net/api/app/top/v8").get().build(),
        ).execute().use { resp ->
            assertEquals(403, resp.code)
        }
        assertEquals(0, probeCalls.get())

        // 再次单次失败也不会立刻触发阈值 2 的探活
        assertFalse(router.onTransportFailure("104.18.42.239").shouldRetryIdempotent)
        assertEquals(0, probeCalls.get())
    }

    @Test
    fun `H3 mode forces quic origins while AUTO does not`() {
        val autoOptions = CronetEdgeRouter.buildExperimentalOptions("172.64.146.116", CronetAlpnMode.AUTO)
        assertFalse(autoOptions.contains("origins_to_force_quic_on"))
        assertFalse(autoOptions.contains("exponential_backoff_on_initial_delay"))

        val h3Options = CronetEdgeRouter.buildExperimentalOptions("172.64.146.116", CronetAlpnMode.H3)
        assertTrue(h3Options.contains("\"origins_to_force_quic_on\":\""))
        assertTrue(h3Options.contains("app-api.pixiv.net:443"))
        assertTrue(h3Options.contains("\"exponential_backoff_on_initial_delay\":false"))

        val h2Options = CronetEdgeRouter.buildExperimentalOptions("172.64.146.116", CronetAlpnMode.H2)
        assertTrue(h2Options.contains("\"exponential_backoff_on_initial_delay\":false"))
        assertFalse(h2Options.contains("origins_to_force_quic_on"))
    }

    @Test
    fun `clearBrokenAlternativeServices removes broken entries while preserving server cache`() {
        val dir = kotlin.io.path.createTempDirectory("cronet-prefs-").toFile()
        try {
            val prefsDir = java.io.File(dir, "prefs").apply { mkdirs() }
            val prefsFile = java.io.File(prefsDir, "local_prefs.json")
            prefsFile.writeText(
                """{"net":{"http_server_properties":{"broken_alternative_services":[{"host":"i.pximg.net","broken_count":35}],"servers":[{"server":"https://i.pximg.net"}],"version":5}}}""",
            )
            CronetEdgeRouter.clearBrokenAlternativeServices(dir)
            val updated = prefsFile.readText()
            assertFalse(updated.contains("broken_alternative_services"))
            assertTrue(updated.contains("https://i.pximg.net"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `cached doh candidates are only read when secure dns is enabled`() {
        val cachedCalls = AtomicInteger(0)
        val routerDisabled = newTestRouter(
            dohEnabled = false,
            candidates = listOf("104.18.42.239", "172.64.145.17"),
            cachedDohProviderOverride = {
                cachedCalls.incrementAndGet()
                listOf("104.18.99.99")
            },
        )
        assertEquals(
            listOf("172.64.145.17", "104.18.42.239"),
            routerDisabled.collectInitialCandidates("104.18.42.239"),
        )
        assertEquals(0, cachedCalls.get())

        val routerEnabled = newTestRouter(
            dohEnabled = true,
            candidates = listOf("104.18.42.239", "172.64.145.17"),
            cachedDohProviderOverride = {
                cachedCalls.incrementAndGet()
                listOf("198.18.0.5", "104.18.99.99")
            },
        )
        assertEquals(
            listOf("104.18.99.99", "172.64.145.17", "104.18.42.239"),
            routerEnabled.collectInitialCandidates("104.18.42.239"),
        )
        assertEquals(1, cachedCalls.get())
    }

    @Test
    fun `live doh query is skipped when built-in candidates succeed and only runs as fallback`() {
        val liveDohCalls = AtomicInteger(0)
        val builtInHealthy = AtomicBoolean(true)
        val router = newTestRouter(
            dohEnabled = true,
            candidates = listOf("104.18.42.239", "172.64.145.17"),
            dohProviderOverride = {
                liveDohCalls.incrementAndGet()
                listOf("104.18.99.99")
            },
            prober = { ip, _, _ ->
                when {
                    builtInHealthy.get() && ip == "172.64.145.17" ->
                        CronetEdgeRouter.ProbeAttempt(ip, 200, "h3", 30)
                    !builtInHealthy.get() && ip == "104.18.99.99" ->
                        CronetEdgeRouter.ProbeAttempt(ip, 200, "h3", 40)
                    else -> CronetEdgeRouter.ProbeAttempt(ip, null, null, 50, "timeout")
                }
            },
        )

        // 首轮内置候选直接命中：绝不阻塞做实时 DoH 查询
        val first = router.probeAndSwitch(force = true)
        assertTrue(first.switched)
        assertEquals("172.64.145.17", first.selectedIp)
        assertEquals(0, liveDohCalls.get())

        // 当全部内置候选不可达时，兜底触发实时 DoH 查询并切到新发现的边缘 IP
        builtInHealthy.set(false)
        val second = router.probeAndSwitch(force = true)
        assertTrue(second.switched)
        assertEquals("104.18.99.99", second.selectedIp)
        assertEquals(1, liveDohCalls.get())
    }

    @Test
    fun `failed engine creation during switch clears selectedIp instead of reporting recovery`() {
        val router = newTestRouter(
            candidates = listOf("104.18.42.239", "172.64.145.17"),
            engineCreator = { ip, _ ->
                if (ip == "172.64.145.17") {
                    throw IllegalStateException("disk full")
                }
                FakeCronetEngine(ip)
            },
            prober = { ip, _, _ ->
                if (ip == "172.64.145.17") {
                    CronetEdgeRouter.ProbeAttempt(ip, 200, "h3", 20)
                } else {
                    CronetEdgeRouter.ProbeAttempt(ip, null, null, 20, "fail")
                }
            },
        )
        router.acquireActiveEngine()!!.release()

        val outcome = router.probeAndSwitch(force = true)
        assertFalse(outcome.switched)
        assertNull(outcome.selectedIp)
        assertNull(outcome.selectedAttempt)
        assertEquals("104.18.42.239", router.getActiveEdgeIp())
    }

    @Test
    fun `canceled probe skips live doh fallback and does not trigger all-failed cooldown`() {
        val now = AtomicLong(10_000L)
        val liveDohCalls = AtomicInteger(0)
        val probeCalls = AtomicInteger(0)
        val canceled = AtomicBoolean(true)

        val router = newTestRouter(
            clockMs = { now.get() },
            failureThreshold = 1,
            dohEnabled = true,
            candidates = listOf("104.18.42.239", "172.64.145.17"),
            dohProviderOverride = {
                liveDohCalls.incrementAndGet()
                listOf("104.18.99.99")
            },
            prober = { ip, _, _ ->
                probeCalls.incrementAndGet()
                CronetEdgeRouter.ProbeAttempt(ip, 200, "h3", 10)
            },
        )
        router.acquireActiveEngine()!!.release()

        // 已取消时触发失败：不跑实时 DoH，且不进入 60s 全失败冷却期
        val canceledFail = router.onTransportFailure("104.18.42.239") { canceled.get() }
        assertFalse(canceledFail.shouldRetryIdempotent)
        assertEquals(0, liveDohCalls.get())

        // 随后非取消请求失败仍可立即探活切换，不会被刚才的取消拉进冷却期
        canceled.set(false)
        val recovered = router.onTransportFailure("104.18.42.239") { false }
        assertTrue(recovered.shouldRetryIdempotent)
        assertEquals("172.64.145.17", recovered.activeIp)
        assertTrue(probeCalls.get() >= 1)
    }

    @Test
    fun `unsatisfied link error disables router once without repeated attempts`() {
        val createAttempts = AtomicInteger(0)
        val router = newTestRouter(
            engineCreator = { _, _ ->
                createAttempts.incrementAndGet()
                throw UnsatisfiedLinkError("libcronet.so missing")
            },
        )

        assertNull(router.acquireActiveEngine())
        assertTrue(router.isUnavailable())
        assertNull(router.acquireActiveEngine())
        assertEquals(1, createAttempts.get())

        val probeOutcome = router.probeAndSwitch(force = true)
        assertTrue(probeOutcome.engineUnavailable)
        assertFalse(probeOutcome.switched)
    }

    @Test
    fun `tcp fallback success adopts pending ECH retry config and rotates engine once`() {
        val freshConfig = CronetEchConfigStore.seedBytes().copyOf().also { it[6] = 0x42 }
        val native = object : CronetEchCoordinator.NativeBridge {
            var configured: ByteArray? = null
            var retrySeq = 0L
            var retryBytes: ByteArray? = null

            override fun ensureHooksInstalled(): Boolean = true
            override fun isAvailable(): Boolean = true
            override fun configure(
                echEnabled: Boolean,
                tcpEchEnabled: Boolean,
                quicEchEnabled: Boolean,
                echConfigList: ByteArray?,
            ) {
                configured = echConfigList?.copyOf()
            }
            override fun getLastRetryConfigs(): ByteArray? = retryBytes?.copyOf()
            override fun getObservationSnapshot(): CronetEchNative.ObservationSnapshot =
                CronetEchNative.ObservationSnapshot(
                    obsSeq = retrySeq,
                    retrySeq = retrySeq,
                    lastIsQuic = false,
                    lastAccepted = false,
                    lastRejected = retrySeq > 0L,
                    tcpAcceptedCount = 0L,
                    tcpRejectedCount = if (retrySeq > 0L) 1L else 0L,
                    quicAcceptedCount = 0L,
                    quicRejectedCount = 0L,
                    lastRetryIsQuic = false,
                )
        }
        val persistence = object : CronetEchConfigStore.Persistence {
            var saved: CronetEchConfigStore.StoredEchConfig? = null
            override fun load(): CronetEchConfigStore.StoredEchConfig? = null
            override fun save(bytes: ByteArray, source: String, updatedAtMs: Long) {
                saved = CronetEchConfigStore.StoredEchConfig(bytes.copyOf(), source, updatedAtMs)
            }
            override fun clear() {
                saved = null
            }
        }
        val coordinator = CronetEchCoordinator(
            nativeBridge = native,
            persistence = persistence,
            tcpExchangeRunner = object : CronetEchCoordinator.TcpExchangeRunner {
                override fun runExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): CronetEchCoordinator.TcpExchangeOutcome = error("Unexpected TCP probe")
            },
            systemDnsFallback = object : CronetEchCoordinator.SystemDnsFallback {
                override fun queryEchConfig(timeoutMs: Long, cancelCheck: () -> Boolean): ByteArray? =
                    error("Unexpected DNS probe")
            },
            tryEchEnabledProvider = { true },
            clockMs = { 1000L },
        )
        val created = mutableListOf<FakeCronetEngine>()
        val router = newTestRouter(
            engineCreator = { ip, _ -> FakeCronetEngine(ip).also { created += it } },
            echCoordinator = coordinator,
        )
        router.acquireActiveEngine()!!.release()
        assertEquals(1, created.size)

        // QUIC 成功不走 TCP 回退分支
        router.onRequestSucceeded("104.18.42.239", usedTcp = false)
        assertEquals(1, created.size)
        assertNull(persistence.saved)

        native.retryBytes = freshConfig
        native.retrySeq = 1L
        router.onRequestSucceeded("104.18.42.239", usedTcp = true)

        assertEquals(CronetEchConfigStore.SOURCE_TCP_RETRY, persistence.saved?.source)
        assertTrue(freshConfig.contentEquals(persistence.saved?.bytes))
        assertTrue(freshConfig.contentEquals(native.configured))
        assertEquals(2, created.size)
        assertTrue(created.first().shutdownCalled.get())
        assertEquals("104.18.42.239", router.getActiveEdgeIp())

        // 同一份 retry_configs 只消费一次，不重复重建引擎
        router.onRequestSucceeded("104.18.42.239", usedTcp = true)
        assertEquals(2, created.size)
    }

    @Test
    fun `interceptor recovers to h3 via pending QUIC retry config when TCP path is reset`() {
        val freshConfig = CronetEchConfigStore.seedBytes().copyOf().also { it[6] = 0x43 }
        val native = FakeEchNativeBridge()
        val coordinator = newEchCoordinator(native)
        native.quicRetryBytes = freshConfig
        native.snapshot = native.snapshot.copy(
            obsSeq = 1L,
            retrySeq = 1L,
            lastIsQuic = true,
            lastRejected = true,
            quicRejectedCount = 1L,
            lastRetryIsQuic = true,
            quicRetrySeq = 1L,
        )

        val probeCalls = AtomicInteger(0)
        val engines = mutableListOf<FakeCronetEngine>()
        val router = newTestRouter(
            candidates = listOf("104.18.42.239", "172.64.145.17"),
            engineCreator = { ip, _ ->
                val first = engines.isEmpty()
                FakeCronetEngine(
                    edgeIp = ip,
                    failWith = if (first) fakeNetworkException(NetworkException.ERROR_CONNECTION_REFUSED) else null,
                    protocol = "h3",
                    responseBody = """{"ok":true,"edge":"$ip"}""",
                ).also { engines += it }
            },
            prober = { ip, _, _ ->
                probeCalls.incrementAndGet()
                CronetEdgeRouter.ProbeAttempt(ip, 200, "h3", 15)
            },
            echCoordinator = coordinator,
        )

        val client = OkHttpClient.Builder()
            .addInterceptor(CronetInterceptor(router))
            .build()
        client.newCall(
            Request.Builder().url("https://app-api.pixiv.net/v1/walkthrough/illusts").get().build(),
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals(Protocol.QUIC, resp.protocol)
            assertTrue(resp.body!!.string().contains("104.18.42.239"))
        }

        assertEquals(2, engines.size)
        assertEquals(0, probeCalls.get())
        assertEquals("104.18.42.239", router.getActiveEdgeIp())
        assertTrue(freshConfig.contentEquals(native.configured))
        assertEquals(CronetEchConfigStore.SOURCE_QUIC_RETRY, native.persistence.saved?.source)
    }

    @Test
    fun `interceptor does not proactively probe ECH on first connection reset without pending retry_configs`() {
        val native = FakeEchNativeBridge()
        val echProbeCalls = AtomicInteger(0)
        val coordinator = newEchCoordinator(
            native = native,
            tcpExchange = { _, _, _ ->
                echProbeCalls.incrementAndGet()
                CronetEchCoordinator.TcpExchangeOutcome(null, null, "ERR_CONNECTION_RESET")
            },
            quicExchange = { _, _, _ ->
                echProbeCalls.incrementAndGet()
                CronetEchCoordinator.TcpExchangeOutcome(null, null, "ERR_QUIC_PROTOCOL_ERROR")
            },
        )

        val probeCalls = AtomicInteger(0)
        val engines = mutableListOf<FakeCronetEngine>()
        val router = newTestRouter(
            candidates = listOf("104.18.42.239", "172.64.145.17"),
            engineCreator = { ip, _ ->
                FakeCronetEngine(
                    edgeIp = ip,
                    failWith = fakeNetworkException(NetworkException.ERROR_CONNECTION_RESET),
                    protocol = "h3",
                    responseBody = """{"ok":true,"edge":"$ip"}""",
                ).also { engines += it }
            },
            prober = { ip, _, _ ->
                probeCalls.incrementAndGet()
                CronetEdgeRouter.ProbeAttempt(ip, 200, "h3", 15)
            },
            echCoordinator = coordinator,
        )

        val client = OkHttpClient.Builder()
            .addInterceptor(CronetInterceptor(router))
            .build()
        val thrown = runCatching {
            client.newCall(
                Request.Builder().url("https://app-api.pixiv.net/v1/walkthrough/illusts").get().build(),
            ).execute().close()
        }.exceptionOrNull()

        assertTrue(thrown is java.io.IOException)
        assertEquals(1, engines.size)
        assertEquals(0, echProbeCalls.get())
        assertEquals(0, probeCalls.get())
        assertEquals("104.18.42.239", router.getActiveEdgeIp())
    }

    @Test
    fun `stale QUIC rejection matching current config rotates engine without disabling ECH`() {
        val native = FakeEchNativeBridge()
        val coordinator = newEchCoordinator(native)
        native.quicRetryBytes = CronetEchConfigStore.seedBytes()
        native.snapshot = native.snapshot.copy(
            obsSeq = 1L,
            retrySeq = 1L,
            lastIsQuic = true,
            lastRejected = true,
            quicRejectedCount = 1L,
            lastRetryIsQuic = true,
            quicRetrySeq = 1L,
        )

        val engineCreates = AtomicInteger(0)
        val router = newTestRouter(
            engineCreator = { ip, _ ->
                engineCreates.incrementAndGet()
                FakeCronetEngine(ip)
            },
            echCoordinator = coordinator,
        )
        router.acquireActiveEngine()!!.release()
        assertEquals(1, engineCreates.get())

        val outcome = router.onTransportFailureWithEch("104.18.42.239", observedQuicEchRejected = true)
        assertTrue(outcome.shouldRetryIdempotent)
        assertTrue(outcome.echRecovered)
        assertEquals(2, engineCreates.get())
        assertTrue(native.lastQuicEnabled)
        assertFalse(coordinator.getStatusSummary().fallbackPlainQuic)
    }

    @Test
    fun `stale rejection allows one cooldown rotation and a subsequent fuse bypasses it once`() {
        val freshConfig = CronetEchConfigStore.seedBytes().copyOf().also { it[6] = 0x45 }
        val native = FakeEchNativeBridge()
        val coordinator = newEchCoordinator(native)
        native.quicRetryBytes = freshConfig
        native.snapshot = native.snapshot.copy(
            obsSeq = 1L,
            retrySeq = 1L,
            lastIsQuic = true,
            lastRejected = true,
            quicRejectedCount = 1L,
            lastRetryIsQuic = true,
            quicRetrySeq = 1L,
        )
        // 并发请求 A 已经消费并刷新成功。
        assertEquals(
            CronetEchCoordinator.PendingRetryAdoption.UPDATED,
            coordinator.adoptPendingRetryConfig(),
        )

        val engineCreates = AtomicInteger(0)
        val router = newTestRouter(
            engineCreator = { ip, _ ->
                engineCreates.incrementAndGet()
                FakeCronetEngine(ip)
            },
            echCoordinator = coordinator,
        )
        router.acquireActiveEngine()!!.release()
        assertEquals(1, engineCreates.get())

        // 请求 B 看到的仍是刷新前那一次拒绝（计数 1），pending 槽已被 A 消费。
        val outcome = router.onTransportFailureWithEch("104.18.42.239", observedQuicEchRejected = true)
        assertTrue(outcome.shouldRetryIdempotent)
        assertTrue(outcome.echRecovered)
        assertEquals(2, engineCreates.get())
        assertTrue(native.lastQuicEnabled)
        assertFalse(coordinator.getStatusSummary().fallbackPlainQuic)

        native.snapshot = native.snapshot.copy(quicRejectedCount = 2L)
        val firstFuse = router.onTransportFailureWithEch("104.18.42.239", observedQuicEchRejected = true)
        assertTrue(firstFuse.shouldRetryIdempotent)
        assertFalse(firstFuse.echRecovered)
        assertEquals(3, engineCreates.get())
        assertFalse(native.lastQuicEnabled)

        val duplicate = router.onTransportFailureWithEch("104.18.42.239", observedQuicEchRejected = true)
        assertTrue(duplicate.shouldRetryIdempotent)
        assertFalse(duplicate.echRecovered)
        assertEquals(3, engineCreates.get())
    }

    @Test
    fun `persistent QUIC ECH rejection after unchanged config refresh fuses instead of looping`() {
        val baseConfig = CronetEchConfigStore.seedBytes().copyOf().also { it[6] = 0x51 }
        val native = FakeEchNativeBridge()
        native.persistence.saved = CronetEchConfigStore.StoredEchConfig(
            baseConfig.copyOf(),
            CronetEchConfigStore.SOURCE_QUIC_RETRY,
            100L,
        )
        val refreshProbeCalls = AtomicInteger(0)
        val coordinator = newEchCoordinator(
            native = native,
            tcpExchange = { _, _, _ ->
                refreshProbeCalls.incrementAndGet()
                native.snapshot = native.snapshot.copy(
                    tcpAcceptedCount = native.snapshot.tcpAcceptedCount + 1L,
                )
                CronetEchCoordinator.TcpExchangeOutcome(200, "h2", null)
            },
            quicExchange = { _, _, _ ->
                CronetEchCoordinator.TcpExchangeOutcome(null, null, "ERR_QUIC_PROTOCOL_ERROR")
            },
        )
        val engineCreates = AtomicInteger(0)
        val router = newTestRouter(
            engineCreator = { ip, _ ->
                engineCreates.incrementAndGet()
                FakeCronetEngine(ip)
            },
            echCoordinator = coordinator,
        )
        router.acquireActiveEngine()!!.release()
        assertEquals(1, engineCreates.get())

        native.snapshot = native.snapshot.copy(quicRejectedCount = 1L)
        val first = router.onTransportFailureWithEch("104.18.42.239", observedQuicEchRejected = true)
        assertTrue(first.shouldRetryIdempotent)
        assertTrue(first.echRecovered)
        assertEquals(1, refreshProbeCalls.get())
        assertEquals(2, engineCreates.get())
        assertFalse(coordinator.getStatusSummary().fallbackPlainQuic)

        // Retry still hits QUIC ECH rejection -> must fuse immediately without running another refresh race.
        native.snapshot = native.snapshot.copy(quicRejectedCount = 2L)
        val fused = router.onTransportFailureWithEch("104.18.42.239", observedQuicEchRejected = true)
        assertTrue(fused.shouldRetryIdempotent)
        assertFalse(fused.echRecovered)
        assertEquals(1, refreshProbeCalls.get())
        assertEquals(3, engineCreates.get())
        assertTrue(coordinator.getStatusSummary().fallbackPlainQuic)
        assertFalse(native.lastQuicEnabled)
    }

    @Test
    fun `stale concurrent rejection after unchanged config verification reuses window without re-running refresh`() {
        val baseConfig = CronetEchConfigStore.seedBytes().copyOf().also { it[6] = 0x53 }
        val native = FakeEchNativeBridge()
        native.persistence.saved = CronetEchConfigStore.StoredEchConfig(
            baseConfig.copyOf(),
            CronetEchConfigStore.SOURCE_QUIC_RETRY,
            100L,
        )
        val refreshProbeCalls = AtomicInteger(0)
        val coordinator = newEchCoordinator(
            native = native,
            tcpExchange = { _, _, _ ->
                refreshProbeCalls.incrementAndGet()
                native.snapshot = native.snapshot.copy(
                    tcpAcceptedCount = native.snapshot.tcpAcceptedCount + 1L,
                )
                CronetEchCoordinator.TcpExchangeOutcome(200, "h2", null)
            },
            quicExchange = { _, _, _ ->
                CronetEchCoordinator.TcpExchangeOutcome(null, null, "ERR_QUIC_PROTOCOL_ERROR")
            },
        )
        val engineCreates = AtomicInteger(0)
        val router = newTestRouter(
            engineCreator = { ip, _ ->
                engineCreates.incrementAndGet()
                FakeCronetEngine(ip)
            },
            echCoordinator = coordinator,
        )
        router.acquireActiveEngine()!!.release()

        // Request A verifies unchanged config after rejection #1 and rotates engine.
        native.snapshot = native.snapshot.copy(quicRejectedCount = 1L)
        val first = router.onTransportFailureWithEch("104.18.42.239", observedQuicEchRejected = true)
        assertTrue(first.shouldRetryIdempotent)
        assertTrue(first.echRecovered)
        assertEquals(1, refreshProbeCalls.get())
        assertEquals(2, engineCreates.get())

        // Stale concurrent Request B from the same rejection #1 must neither fuse nor trigger a second refresh race.
        val stale = router.onTransportFailureWithEch("104.18.42.239", observedQuicEchRejected = true)
        assertTrue(stale.shouldRetryIdempotent)
        assertTrue(stale.echRecovered)
        assertEquals(1, refreshProbeCalls.get())
        assertEquals(2, engineCreates.get())
        assertFalse(coordinator.getStatusSummary().fallbackPlainQuic)
    }

    @Test
    fun `sibling router rotates once on SAME_AS_CURRENT retry after other router fused to plain QUIC`() {
        val freshConfig = CronetEchConfigStore.seedBytes().copyOf().also { it[6] = 0x54 }
        val native = FakeEchNativeBridge()
        val coordinator = newEchCoordinator(native)
        native.quicRetryBytes = freshConfig
        native.snapshot = native.snapshot.copy(
            obsSeq = 1L,
            retrySeq = 1L,
            quicRejectedCount = 1L,
            lastRetryIsQuic = true,
            quicRetrySeq = 1L,
        )
        assertEquals(
            CronetEchCoordinator.PendingRetryAdoption.UPDATED,
            coordinator.adoptPendingRetryConfig(),
        )

        val apiCreates = AtomicInteger(0)
        val imageCreates = AtomicInteger(0)
        val apiRouter = newTestRouter(
            engineCreator = { ip, _ ->
                apiCreates.incrementAndGet()
                FakeCronetEngine(ip)
            },
            echCoordinator = coordinator,
        )
        val imageRouter = newTestRouter(
            engineCreator = { ip, _ ->
                imageCreates.incrementAndGet()
                FakeCronetEngine(ip)
            },
            echCoordinator = coordinator,
        )
        apiRouter.acquireActiveEngine()!!.release()
        imageRouter.acquireActiveEngine()!!.release()

        // API router triggers plain-QUIC fallback.
        native.snapshot = native.snapshot.copy(quicRejectedCount = 2L)
        val apiOutcome = apiRouter.onTransportFailureWithEch("104.18.42.239", observedQuicEchRejected = true)
        assertFalse(apiOutcome.echRecovered)
        assertEquals(2, apiCreates.get())
        assertEquals(1, imageCreates.get())

        // Image router's old engine fails and produces a SAME_AS_CURRENT retry_configs -> must rotate once.
        native.quicRetryBytes = freshConfig
        native.snapshot = native.snapshot.copy(
            obsSeq = 2L,
            retrySeq = 2L,
            quicRejectedCount = 3L,
            lastRetryIsQuic = true,
            quicRetrySeq = 2L,
        )
        val imageSameAsCurrent = imageRouter.onTransportFailureWithEch("104.18.42.239", observedQuicEchRejected = true)
        assertTrue(imageSameAsCurrent.shouldRetryIdempotent)
        assertFalse(imageSameAsCurrent.echRecovered)
        assertEquals(2, imageCreates.get())

        // Another SAME_AS_CURRENT retry for the same fallback generation must not rotate again.
        native.snapshot = native.snapshot.copy(
            obsSeq = 3L,
            retrySeq = 3L,
            quicRejectedCount = 4L,
            lastRetryIsQuic = true,
            quicRetrySeq = 3L,
        )
        val imageDuplicate = imageRouter.onTransportFailureWithEch("104.18.42.239", observedQuicEchRejected = true)
        assertTrue(imageDuplicate.shouldRetryIdempotent)
        assertFalse(imageDuplicate.echRecovered)
        assertEquals(2, imageCreates.get())
    }

    @Test
    fun `sibling router sharing coordinator rotates once when other router fuses to plain QUIC`() {
        val freshConfig = CronetEchConfigStore.seedBytes().copyOf().also { it[6] = 0x52 }
        val native = FakeEchNativeBridge()
        val coordinator = newEchCoordinator(native)
        native.quicRetryBytes = freshConfig
        native.snapshot = native.snapshot.copy(
            obsSeq = 1L,
            retrySeq = 1L,
            quicRejectedCount = 1L,
            lastRetryIsQuic = true,
            quicRetrySeq = 1L,
        )
        assertEquals(
            CronetEchCoordinator.PendingRetryAdoption.UPDATED,
            coordinator.adoptPendingRetryConfig(),
        )

        val apiCreates = AtomicInteger(0)
        val imageCreates = AtomicInteger(0)
        val apiRouter = newTestRouter(
            engineCreator = { ip, _ ->
                apiCreates.incrementAndGet()
                FakeCronetEngine(ip)
            },
            echCoordinator = coordinator,
        )
        val imageRouter = newTestRouter(
            engineCreator = { ip, _ ->
                imageCreates.incrementAndGet()
                FakeCronetEngine(ip)
            },
            echCoordinator = coordinator,
        )
        apiRouter.acquireActiveEngine()!!.release()
        imageRouter.acquireActiveEngine()!!.release()
        assertEquals(1, apiCreates.get())
        assertEquals(1, imageCreates.get())

        // API router triggers plain-QUIC fallback and rotates itself.
        native.snapshot = native.snapshot.copy(quicRejectedCount = 2L)
        val apiOutcome = apiRouter.onTransportFailureWithEch("104.18.42.239", observedQuicEchRejected = true)
        assertTrue(apiOutcome.shouldRetryIdempotent)
        assertFalse(apiOutcome.echRecovered)
        assertEquals(2, apiCreates.get())
        assertEquals(1, imageCreates.get())

        // Image router sees rejection on its unrotated engine -> must rotate once for the same fallback generation.
        val imageFirst = imageRouter.onTransportFailureWithEch("104.18.42.239", observedQuicEchRejected = true)
        assertTrue(imageFirst.shouldRetryIdempotent)
        assertFalse(imageFirst.echRecovered)
        assertEquals(2, imageCreates.get())

        // Subsequent rejection on image router for the same fallback generation must not rotate again.
        val imageDuplicate = imageRouter.onTransportFailureWithEch("104.18.42.239", observedQuicEchRejected = true)
        assertTrue(imageDuplicate.shouldRetryIdempotent)
        assertFalse(imageDuplicate.echRecovered)
        assertEquals(2, imageCreates.get())
    }

    @Test
    fun `QUIC failure on UDP-blocked edge where TCP ECH still succeeds does not deadlock edge failover`() {
        val native = FakeEchNativeBridge()
        val coordinator = newEchCoordinator(
            native = native,
            tcpExchange = { _, _, _ ->
                native.snapshot = native.snapshot.copy(
                    tcpAcceptedCount = native.snapshot.tcpAcceptedCount + 1L,
                )
                CronetEchCoordinator.TcpExchangeOutcome(200, "h2", null)
            },
            quicExchange = { _, _, _ ->
                CronetEchCoordinator.TcpExchangeOutcome(null, null, "ERR_QUIC_PROTOCOL_ERROR")
            },
        )
        val probeCalls = AtomicInteger(0)
        val router = newTestRouter(
            candidates = listOf("104.18.42.239", "172.64.145.17"),
            prober = { ip, _, _ ->
                probeCalls.incrementAndGet()
                if (ip == "172.64.145.17") {
                    CronetEdgeRouter.ProbeAttempt(ip, 200, "h3", 15)
                } else {
                    CronetEdgeRouter.ProbeAttempt(ip, null, null, 300, "udp blocked")
                }
            },
            echCoordinator = coordinator,
        )
        router.acquireActiveEngine()!!.release()

        val first = router.onTransportFailureWithEch("104.18.42.239", observedQuicEchRejected = false)
        assertFalse(first.echRecovered)
        assertFalse(first.shouldRetryIdempotent)

        val second = router.onTransportFailureWithEch("104.18.42.239", observedQuicEchRejected = false)
        assertFalse(second.echRecovered)
        assertTrue(second.shouldRetryIdempotent)
        assertEquals("172.64.145.17", router.getActiveEdgeIp())
        assertTrue(probeCalls.get() > 0)
    }

    @Test
    fun `probeAndSwitch rotates active engine when ECH refresh recovers the same edge IP`() {
        val freshConfig = CronetEchConfigStore.seedBytes().copyOf().also { it[6] = 0x61 }
        val native = FakeEchNativeBridge()
        val coordinator = newEchCoordinator(
            native = native,
            quicExchange = { _, _, _ ->
                native.quicRetryBytes = freshConfig
                native.snapshot = native.snapshot.copy(
                    retrySeq = 1L,
                    quicRetrySeq = 1L,
                    quicRejectedCount = 1L,
                    lastRetryIsQuic = true,
                )
                CronetEchCoordinator.TcpExchangeOutcome(null, null, "ERR_ECH_REJECTED")
            },
        )
        val engineCreates = AtomicInteger(0)
        val probeRound = AtomicInteger(0)
        val router = newTestRouter(
            candidates = listOf("104.18.42.239"),
            engineCreator = { ip, _ ->
                engineCreates.incrementAndGet()
                FakeCronetEngine(ip)
            },
            prober = { ip, _, _ ->
                if (probeRound.incrementAndGet() == 1) {
                    CronetEdgeRouter.ProbeAttempt(ip, null, null, 20, "ech rejected")
                } else {
                    CronetEdgeRouter.ProbeAttempt(ip, 200, "h3", 15)
                }
            },
            echCoordinator = coordinator,
        )
        router.acquireActiveEngine()!!.release()
        assertEquals(1, engineCreates.get())

        val outcome = router.probeAndSwitch(force = true)
        assertEquals("104.18.42.239", outcome.selectedIp)
        assertEquals(2, engineCreates.get())
    }

    @Test
    fun `DEFAULT_EDGE_IPS excludes 162_159_0_1 which returns 1034 for i_pximg_net`() {
        assertFalse("162.159.0.1" in CronetEdgeRouter.DEFAULT_EDGE_IPS)
        assertTrue(CronetEdgeRouter.DEFAULT_EDGE_IPS.isNotEmpty())
    }

    @Test
    fun `pickBestAttempt ignores edgeIpRestricted error 1034 candidates`() {
        val attempts = listOf(
            CronetEdgeRouter.ProbeAttempt("162.159.140.220", 403, "h3", 10, edgeIpRestricted = true),
            CronetEdgeRouter.ProbeAttempt("172.66.0.218", 200, "h3", 12, edgeIpRestricted = true),
            CronetEdgeRouter.ProbeAttempt("104.18.42.239", 200, "h3", 80),
        )
        assertNull(attempts[0].tier)
        assertFalse(attempts[0].isReachable)
        assertEquals("104.18.42.239", CronetEdgeRouter.pickBestAttempt(attempts)?.ip)
        assertNull(CronetEdgeRouter.pickBestAttempt(attempts.take(2)))
    }

    @Test
    fun `CF Error 1034 immediately evicts restricted API edge switches and retries GET and POST transparently`() {
        val restrictedIp = "162.159.140.220"
        val restrictedIp2 = "172.66.0.218"
        val healthyIp = "104.18.42.239"
        var discovered: String? = restrictedIp
        val store = InMemoryIpStore(restrictedIp)
        val evicted = mutableListOf<String>()
        val probedIps = mutableListOf<String>()
        val engines = mutableMapOf<String, FakeCronetEngine>()

        val router = newTestRouter(
            store = store,
            candidates = listOf(healthyIp, "172.64.145.17"),
            discoveredIpProvider = { discovered },
            onRestrictedEdgeEvicted = { ip ->
                evicted += ip
                if (discovered == ip) discovered = null
            },
            engineCreator = { ip, _ ->
                if (ip == restrictedIp || ip == restrictedIp2) {
                    FakeCronetEngine(
                        edgeIp = ip,
                        statusCode = 403,
                        responseBody = "error code: 1034",
                        contentType = "text/plain; charset=UTF-8",
                    )
                } else {
                    FakeCronetEngine(edgeIp = ip, statusCode = 200, responseBody = """{"ok":true}""")
                }.also { engines[ip] = it }
            },
            prober = { ip, _, _ ->
                probedIps += ip
                CronetEdgeRouter.ProbeAttempt(ip, 200, "h3", 25, reachedOrigin = true)
            },
        )

        val client = OkHttpClient.Builder().addInterceptor(CronetInterceptor(router)).build()
        client.newCall(
            Request.Builder().url("https://app-api.pixiv.net/v1/illust/recommended").get().build(),
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals("""{"ok":true}""", resp.body?.string())
        }

        assertEquals(listOf(restrictedIp), evicted)
        assertNull(discovered)
        assertFalse(restrictedIp in probedIps)
        assertEquals(healthyIp, router.getActiveEdgeIp())
        assertEquals(healthyIp, store.savedIp)
        assertTrue(engines.getValue(restrictedIp).shutdownCalled.get())

        // 模拟另一个受限节点：POST 可重放请求遇到 1034 同样在边缘即被拒，可安全切节点重试
        assertTrue(router.forceEdgeIpForTest(restrictedIp2))
        client.newCall(
            Request.Builder()
                .url("https://app-api.pixiv.net/v2/illust/bookmark/add")
                .post("illust_id=1".toRequestBody())
                .build(),
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals("""{"ok":true}""", resp.body?.string())
        }
        assertEquals(healthyIp, router.getActiveEdgeIp())
        assertTrue(restrictedIp2 in evicted)
        assertTrue(engines.getValue(restrictedIp2).shutdownCalled.get())
    }

    @Test
    fun `CF Error 1034 still switches off restricted edge to clean fallback even if probe finds no reachable ip`() {
        val restrictedIp = "162.159.140.220"
        val fallbackIp = "104.18.42.239"
        val store = InMemoryIpStore(restrictedIp)
        val router = newTestRouter(
            store = store,
            candidates = listOf(fallbackIp),
            discoveredIpProvider = { restrictedIp },
            engineCreator = { ip, _ ->
                if (ip == restrictedIp) {
                    FakeCronetEngine(
                        edgeIp = ip,
                        statusCode = 403,
                        responseBody = "error code: 1034\n",
                        contentType = "text/plain; charset=UTF-8",
                    )
                } else {
                    FakeCronetEngine(edgeIp = ip, statusCode = 200, responseBody = """{"recovered":true}""")
                }
            },
            prober = { ip, _, _ -> CronetEdgeRouter.ProbeAttempt(ip, null, null, 50, "timeout") },
        )

        val client = OkHttpClient.Builder().addInterceptor(CronetInterceptor(router)).build()
        client.newCall(
            Request.Builder().url("https://app-api.pixiv.net/v1/illust/detail?illust_id=1").get().build(),
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals("""{"recovered":true}""", resp.body?.string())
        }

        assertEquals(fallbackIp, router.getActiveEdgeIp())
        assertNull(store.savedIp)
    }

    @Test
    fun `CF Error 1034 on alternate image edge evicts it and falls back to healthy active image edge`() =
        withCloudflareImages {
            val activeHealthy = "104.18.14.19"
            val restrictedAlt = "162.159.0.1"
            val evicted = mutableListOf<String>()
            var record = CfDiscoveredEdges(null, 0L, activeHealthy, 1_000L, listOf(restrictedAlt))
            val router = newTestRouter(
                candidates = listOf(activeHealthy),
                discoveredIpProvider = { record.imageIp },
                isImageLoadingRouter = true,
                imageRecordProvider = { record },
                onRestrictedEdgeEvicted = { ip ->
                    evicted += ip
                    record = record.withoutImageIp(ip)
                },
                engineCreator = { ip, _ ->
                    if (ip == restrictedAlt) {
                        FakeCronetEngine(
                            edgeIp = ip,
                            statusCode = 403,
                            responseBody = "error code: 1034",
                            contentType = "text/plain; charset=UTF-8",
                        )
                    } else {
                        FakeCronetEngine(edgeIp = ip, statusCode = 200, responseBody = "jpeg-bytes")
                    }
                },
            )

            val url = (1..20).map { "https://i.pximg.net/$it.jpg" }.first {
                CronetEdgeRouter.imageEdgeForUrl(it, listOf(activeHealthy, restrictedAlt)) == restrictedAlt
            }
            val client = OkHttpClient.Builder().addInterceptor(CronetInterceptor(router)).build()
            client.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("jpeg-bytes", resp.body?.string())
                assertEquals(activeHealthy, resp.request.tag(CronetInterceptor.ImageEdgeAffinity::class.java)?.ip)
            }

            assertEquals(listOf(restrictedAlt), evicted)
            assertTrue(record.imageAlternates.isEmpty())
            assertNull(router.selectImageEdge(url))
        }

    @Test
    fun `manual preferred edge lock is respected even on CF Error 1034`() {
        val lockedIp = "162.159.140.220"
        val evicted = mutableListOf<String>()
        val router = newTestRouter(
            candidates = listOf("104.18.42.239"),
            userPreferredIpProvider = { lockedIp },
            onRestrictedEdgeEvicted = { evicted += it },
            engineCreator = { ip, _ ->
                FakeCronetEngine(
                    edgeIp = ip,
                    statusCode = 403,
                    responseBody = "error code: 1034",
                    contentType = "text/plain; charset=UTF-8",
                )
            },
        )
        val client = OkHttpClient.Builder().addInterceptor(CronetInterceptor(router)).build()
        client.newCall(
            Request.Builder().url("https://app-api.pixiv.net/v1/illust/detail?illust_id=1").get().build(),
        ).execute().use { resp ->
            assertEquals(403, resp.code)
            assertEquals("error code: 1034", resp.body?.string())
        }
        assertTrue(evicted.isEmpty())
        assertEquals(lockedIp, router.getActiveEdgeIp())
    }

    @Test
    fun `onEdgeIpRestricted still leaves restricted activeEdgeIp even when caller is canceled mid-probe`() {
        val restrictedIp = "162.159.140.220"
        val fallbackIp = "104.18.42.239"
        val engines = mutableMapOf<String, FakeCronetEngine>()
        val router = newTestRouter(
            candidates = listOf(fallbackIp),
            discoveredIpProvider = { restrictedIp },
            engineCreator = { ip, _ -> FakeCronetEngine(ip).also { engines[ip] = it } },
            prober = { ip, _, _ -> CronetEdgeRouter.ProbeAttempt(ip, null, null, 10, "cancelled") },
        )
        router.acquireActiveEngine()!!.release()
        assertEquals(restrictedIp, router.getActiveEdgeIp())

        val outcome = router.onEdgeIpRestricted(restrictedIp) { true }
        assertTrue(outcome.shouldRetryIdempotent)
        assertEquals(fallbackIp, outcome.activeIp)
        assertEquals(fallbackIp, router.getActiveEdgeIp())
        assertTrue(engines.getValue(restrictedIp).shutdownCalled.get())
        // 已取消调用路径采用 O(1) 惰性重置，不在取消线程上同步重建新引擎
        assertFalse(fallbackIp in engines)
        // 后续新请求惰性创建健康兜底引擎
        val next = router.acquireActiveEngine()!!
        try {
            assertEquals(fallbackIp, next.edgeIp)
            assertTrue(fallbackIp in engines)
        } finally {
            next.release()
        }
    }

    @Test
    fun `headersFrom tolerates non-ASCII values and invalid header names without throwing`() {
        val headers = CronetEdgeRouter.headersFrom(
            mapOf(
                "content-type" to listOf("text/plain; charset=UTF-8"),
                "x-custom-utf8" to listOf("中文值"),
                ":status" to listOf("403"),
                "" to listOf("empty-name"),
            ),
        )
        assertEquals("text/plain; charset=UTF-8", headers["content-type"])
        assertEquals("中文值", headers["x-custom-utf8"])
        assertTrue(CfBlockDetector.mayBeCfEdgeIpRestricted(403, headers))
    }

    private fun newTestRouter(
        clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
        store: InMemoryIpStore = InMemoryIpStore(),
        storageAllocator: CronetEdgeRouter.StorageAllocator = NoOpStorageAllocator(),
        candidates: List<String> = listOf("104.18.42.239", "172.64.145.17"),
        failureThreshold: Int = CronetEdgeRouter.DEFAULT_FAILURE_THRESHOLD,
        switchCooldownMs: Long = CronetEdgeRouter.DEFAULT_SWITCH_COOLDOWN_MS,
        allFailedCooldownMs: Long = CronetEdgeRouter.DEFAULT_ALL_FAILED_COOLDOWN_MS,
        dohIps: List<String> = emptyList(),
        dohEnabled: Boolean = false,
        cachedDohProviderOverride: (() -> List<String>)? = null,
        dohProviderOverride: (() -> List<String>)? = null,
        engineCreator: (String, File?) -> CronetEngine = { ip, _ -> FakeCronetEngine(ip) },
        prober: (String, Long, AtomicBoolean) -> CronetEdgeRouter.ProbeAttempt = { ip, _, _ ->
            CronetEdgeRouter.ProbeAttempt(ip, 200, "h3", 20)
        },
        echCoordinator: CronetEchCoordinator? = null,
        userPreferredIpProvider: () -> String? = { CfPreferredEdgeStore.activeIpv4OrNull() },
        discoveredIpProvider: () -> String? = { null },
        isImageLoadingRouter: Boolean = false,
        imageRouterFactory: (() -> CronetEdgeRouter)? = null,
        imageRecordProvider: () -> CfDiscoveredEdges = { CfDiscoveredEdges.load() },
        onRestrictedEdgeEvicted: (String) -> Unit = {},
    ): CronetEdgeRouter {
        val directExecutor = Executor { it.run() }
        val directService = DirectExecutorService(directExecutor)
        return CronetEdgeRouter(
            engineFactory = object : CronetEdgeRouter.EngineFactory {
                override fun create(edgeIp: String, storageDir: File?): CronetEngine =
                    engineCreator(edgeIp, storageDir)
            },
            edgeProbe = object : CronetEdgeRouter.EdgeProbe {
                override fun probe(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelSignal: AtomicBoolean,
                ): CronetEdgeRouter.ProbeAttempt = prober(edgeIp, timeoutMs, cancelSignal)
            },
            dohIpProvider = object : CronetEdgeRouter.DohIpProvider {
                override fun getCachedCandidateIps(): List<String> =
                    cachedDohProviderOverride?.invoke() ?: emptyList()

                override fun fetchCandidateIps(timeoutMs: Long, cancelCheck: () -> Boolean): List<String> =
                    dohProviderOverride?.invoke() ?: dohIps
            },
            preferredIpStore = store,
            storageAllocator = storageAllocator,
            defaultCandidates = candidates,
            failureThreshold = failureThreshold,
            switchCooldownMs = switchCooldownMs,
            allFailedCooldownMs = allFailedCooldownMs,
            clockMs = clockMs,
            probeExecutor = directService,
            shutdownExecutor = directService,
            dohEnabledProvider = { dohEnabled },
            userPreferredIpProvider = userPreferredIpProvider,
            echCoordinator = echCoordinator,
            echEngineRotateExecutor = directService,
            discoveredIpProvider = discoveredIpProvider,
            imageRouterFactory = imageRouterFactory,
            isImageLoadingRouter = isImageLoadingRouter,
            imageRecordProvider = imageRecordProvider,
            onRestrictedEdgeEvicted = onRestrictedEdgeEvicted,
        )
    }

    private class InMemoryIpStore(var savedIp: String? = null) : CronetEdgeRouter.PreferredIpStore {
        override fun load(): String? = savedIp
        override fun save(ip: String) {
            savedIp = ip
        }

        override fun clearIfMatches(ip: String) {
            if (savedIp == ip) {
                savedIp = null
            }
        }
    }

    private class NoOpStorageAllocator : CronetEdgeRouter.StorageAllocator {
        override fun allocate(): File? = null
        override fun release(dir: File?) {}
    }

    private class DirectExecutorService(private val delegate: Executor) :
        java.util.concurrent.AbstractExecutorService() {
        private var shutdown = false
        override fun shutdown() {
            shutdown = true
        }
        override fun shutdownNow(): MutableList<Runnable> {
            shutdown = true
            return mutableListOf()
        }
        override fun isShutdown(): Boolean = shutdown
        override fun isTerminated(): Boolean = shutdown
        override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true
        override fun execute(command: Runnable) {
            delegate.execute(command)
        }
    }

    private class FakeCronetEngine(
        val edgeIp: String,
        private val failWith: CronetException? = null,
        private val statusCode: Int = 200,
        private val responseBody: String = """{"ok":true}""",
        private val protocol: String = "h3",
        private val onRequestStart: (() -> Unit)? = null,
        private val stallAfterFirstRead: Boolean = false,
        private val responseHeadersDelayMs: Long = 0,
        private val beforeRead: ((Int) -> Unit)? = null,
        private val contentType: String = "application/json",
    ) : CronetEngine() {
        val shutdownCalled = AtomicBoolean(false)
        val requestCount = AtomicInteger(0)
        val readCount = AtomicInteger(0)
        val secondRead = CountDownLatch(1)
        val thirdRead = CountDownLatch(1)
        val bodyCompleted = CountDownLatch(1)
        val canceled = CountDownLatch(1)

        override fun getVersionString(): String = "fake-cronet"
        override fun shutdown() {
            shutdownCalled.set(true)
        }
        override fun startNetLogToFile(fileName: String?, logAll: Boolean) {}
        override fun stopNetLog() {}

        @Deprecated("Deprecated in CronetEngine")
        override fun getGlobalMetricsDeltas(): ByteArray = ByteArray(0)
        override fun openConnection(url: URL?): URLConnection = throw UnsupportedOperationException()
        override fun createURLStreamHandlerFactory(): URLStreamHandlerFactory = throw UnsupportedOperationException()

        override fun newUrlRequestBuilder(
            url: String,
            callback: UrlRequest.Callback,
            executor: Executor,
        ): UrlRequest.Builder = object : UrlRequest.Builder() {
            override fun setHttpMethod(method: String?): UrlRequest.Builder = this
            override fun addHeader(header: String?, value: String?): UrlRequest.Builder = this
            override fun disableCache(): UrlRequest.Builder = this
            override fun setPriority(priority: Int): UrlRequest.Builder = this
            override fun setUploadDataProvider(
                uploadDataProvider: UploadDataProvider?,
                executor: Executor?,
            ): UrlRequest.Builder = this
            override fun allowDirectExecutor(): UrlRequest.Builder = this

            override fun build(): UrlRequest = object : UrlRequest() {
                private val bytes = responseBody.toByteArray()
                private var offset = 0
                private val done = AtomicBoolean(false)
                private val info = object : UrlResponseInfo() {
                    override fun getUrl(): String = url
                    override fun getUrlChain(): MutableList<String> = mutableListOf(url)
                    override fun getHttpStatusCode(): Int = statusCode
                    override fun getHttpStatusText(): String = if (statusCode == 200) "OK" else "ERR"
                    override fun getAllHeadersAsList(): MutableList<MutableMap.MutableEntry<String, String>> =
                        mutableListOf()
                    override fun getAllHeaders(): MutableMap<String, MutableList<String>> =
                        Collections.singletonMap("content-type", mutableListOf(contentType))
                    override fun wasCached(): Boolean = false
                    override fun getNegotiatedProtocol(): String = protocol
                    override fun getProxyServer(): String = ""
                    override fun getReceivedByteCount(): Long = bytes.size.toLong()
                }

                override fun start() {
                    requestCount.incrementAndGet()
                    onRequestStart?.invoke()
                    executor.execute {
                        if (responseHeadersDelayMs > 0) Thread.sleep(responseHeadersDelayMs)
                        if (failWith != null) {
                            done.set(true)
                            callback.onFailed(this, null, failWith)
                        } else {
                            callback.onResponseStarted(this, info)
                        }
                    }
                }

                override fun followRedirect() {}

                override fun read(buffer: ByteBuffer) {
                    val readNumber = readCount.incrementAndGet()
                    if (readNumber == 2) secondRead.countDown()
                    if (readNumber == 3) thirdRead.countDown()
                    if (stallAfterFirstRead && readNumber > 1) return
                    executor.execute {
                        beforeRead?.invoke(readNumber)
                        if (offset < bytes.size) {
                            val n = minOf(buffer.remaining(), bytes.size - offset)
                            buffer.put(bytes, offset, n)
                            offset += n
                            callback.onReadCompleted(this, info, buffer)
                        } else {
                            done.set(true)
                            callback.onSucceeded(this, info)
                            bodyCompleted.countDown()
                        }
                    }
                }

                override fun cancel() {
                    if (done.compareAndSet(false, true)) {
                        canceled.countDown()
                        executor.execute { callback.onCanceled(this, info) }
                    }
                }
                override fun isDone(): Boolean = done.get()
                override fun getStatus(listener: StatusListener?) {}
            }
        }
    }

    private class RecordingPersistence : CronetEchConfigStore.Persistence {
        var saved: CronetEchConfigStore.StoredEchConfig? = null
        override fun load(): CronetEchConfigStore.StoredEchConfig? = saved
        override fun save(bytes: ByteArray, source: String, updatedAtMs: Long) {
            saved = CronetEchConfigStore.StoredEchConfig(bytes.copyOf(), source, updatedAtMs)
        }
        override fun clear() {
            saved = null
        }
    }

    private class FakeEchNativeBridge : CronetEchCoordinator.NativeBridge {
        val persistence = RecordingPersistence()

        @Volatile
        var configured: ByteArray? = null

        @Volatile
        var lastQuicEnabled = false

        @Volatile
        var quicRetryBytes: ByteArray? = null

        @Volatile
        var tcpRetryBytes: ByteArray? = null

        @Volatile
        var snapshot = CronetEchNative.ObservationSnapshot(
            0L, 0L, false, false, false, 0L, 0L, 0L, 0L,
        )

        override fun ensureHooksInstalled(): Boolean = true
        override fun isAvailable(): Boolean = true
        override fun configure(
            echEnabled: Boolean,
            tcpEchEnabled: Boolean,
            quicEchEnabled: Boolean,
            echConfigList: ByteArray?,
        ) {
            configured = echConfigList?.copyOf()
            lastQuicEnabled = quicEchEnabled
        }
        override fun getLastRetryConfigs(): ByteArray? = (quicRetryBytes ?: tcpRetryBytes)?.copyOf()
        override fun getQuicRetryConfigs(): ByteArray? = quicRetryBytes?.copyOf()
        override fun getTcpRetryConfigs(): ByteArray? = tcpRetryBytes?.copyOf()
        override fun getObservationSnapshot(): CronetEchNative.ObservationSnapshot = snapshot
    }

    private fun newEchCoordinator(
        native: FakeEchNativeBridge,
        tryEch: Boolean = true,
        tcpExchange: (String, Long, () -> Boolean) -> CronetEchCoordinator.TcpExchangeOutcome = { _, _, _ ->
            CronetEchCoordinator.TcpExchangeOutcome(null, null, "tcp reset")
        },
        quicExchange: (String, Long, () -> Boolean) -> CronetEchCoordinator.TcpExchangeOutcome = { _, _, _ ->
            CronetEchCoordinator.TcpExchangeOutcome(null, null, "quic rejected")
        },
        dnsFallback: () -> ByteArray? = { null },
    ): CronetEchCoordinator = CronetEchCoordinator(
        nativeBridge = native,
        persistence = native.persistence,
        tcpExchangeRunner = object : CronetEchCoordinator.TcpExchangeRunner {
            override fun runExchange(
                edgeIp: String,
                timeoutMs: Long,
                cancelCheck: () -> Boolean,
            ): CronetEchCoordinator.TcpExchangeOutcome = tcpExchange(edgeIp, timeoutMs, cancelCheck)

            override fun runQuicExchange(
                edgeIp: String,
                timeoutMs: Long,
                cancelCheck: () -> Boolean,
            ): CronetEchCoordinator.TcpExchangeOutcome = quicExchange(edgeIp, timeoutMs, cancelCheck)
        },
        systemDnsFallback = object : CronetEchCoordinator.SystemDnsFallback {
            override fun queryEchConfig(timeoutMs: Long, cancelCheck: () -> Boolean): ByteArray? =
                dnsFallback()
        },
        tryEchEnabledProvider = { tryEch },
        directConnectEnabledProvider = { true },
        clockMs = { 1000L },
    )

    private fun fakeNetworkException(code: Int): NetworkException =
        object : NetworkException("net error $code", null) {
            override fun getErrorCode(): Int = code
            override fun getCronetInternalErrorCode(): Int = -1
            override fun immediatelyRetryable(): Boolean = false
        }
}
