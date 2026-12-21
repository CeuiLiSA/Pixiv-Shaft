package ceui.pixiv.download

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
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

class LowSpeedRecoveryTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val fastPolicy = LowSpeedPolicy(
        sampleIntervalMs = 100L,
        warmupSamples = 2,
        burstPeakMinRateBps = 192L * 1024,
        burstDropPercent = 25L,
        burstCollapseCeilingBps = 128L * 1024,
        burstSlowStreak = 2,
        floorRateBps = 64L * 1024,
        floorSlowStreak = 3,
        minRemainingBytes = 64L * 1024,
        maxReconnects = 4,
        maxUnhelpfulReconnects = 1,
        recoveryMinSpeedupFactor = 2L,
        recoveryMinBurstBps = 128L * 1024,
    )

    // ---------- LowSpeedMonitor deterministic state-machine tests ----------

    @Test
    fun `monitor detects burst collapse after two slow ticks`() {
        val monitor = LowSpeedMonitor()
        var now = 1_000_000_000L
        var bytes = 0L
        val total = 4L * 1024 * 1024
        monitor.beginAttempt(now, bytes)

        // Tick 1: 4 MB/s burst
        now += 1_000_000_000L
        bytes += 1024L * 1024
        assertEquals(LowSpeedMonitor.Verdict.KeepReading, monitor.sample(now, bytes, total - bytes))

        // Tick 2: drops to 32 KB/s (first slow sample)
        now += 1_000_000_000L
        bytes += 32L * 1024
        assertEquals(LowSpeedMonitor.Verdict.KeepReading, monitor.sample(now, bytes, total - bytes))

        // Tick 3: stays at 32 KB/s -> burst_collapse reconnect
        now += 1_000_000_000L
        bytes += 32L * 1024
        val verdict = monitor.sample(now, bytes, total - bytes)
        assertTrue("expected Reconnect, got $verdict", verdict is LowSpeedMonitor.Verdict.Reconnect)
        assertEquals("burst_collapse", (verdict as LowSpeedMonitor.Verdict.Reconnect).reason)
        assertEquals(1, verdict.attempt)
    }

    @Test
    fun `monitor does not reconnect when speed drops from very fast to still fast`() {
        val monitor = LowSpeedMonitor()
        var now = 1_000_000_000L
        var bytes = 0L
        val total = 20L * 1024 * 1024
        monitor.beginAttempt(now, bytes)

        // Tick 1: 10 MB/s
        now += 1_000_000_000L
        bytes += 10L * 1024 * 1024
        assertEquals(LowSpeedMonitor.Verdict.KeepReading, monitor.sample(now, bytes, total - bytes))

        // Ticks 2-5: 1 MB/s (10% of peak, but still far above 128 KB/s ceiling)
        repeat(4) {
            now += 1_000_000_000L
            bytes += 1024L * 1024
            assertEquals(LowSpeedMonitor.Verdict.KeepReading, monitor.sample(now, bytes, total - bytes))
        }
        assertEquals(0, monitor.reconnectCount)
    }

    @Test
    fun `monitor detects sustained low speed from byte zero after warmup`() {
        val monitor = LowSpeedMonitor()
        var now = 1_000_000_000L
        var bytes = 0L
        val total = 2L * 1024 * 1024
        monitor.beginAttempt(now, bytes)

        // Warmup ticks 1-2 + slow ticks 3-4: still reading
        repeat(4) {
            now += 1_000_000_000L
            bytes += 24L * 1024
            assertEquals(LowSpeedMonitor.Verdict.KeepReading, monitor.sample(now, bytes, total - bytes))
        }
        // Tick 5 (3rd slow sample after 2 warmup samples): triggers sustained_low_speed
        now += 1_000_000_000L
        bytes += 24L * 1024
        val verdict = monitor.sample(now, bytes, total - bytes)
        assertTrue(verdict is LowSpeedMonitor.Verdict.Reconnect)
        assertEquals("sustained_low_speed", (verdict as LowSpeedMonitor.Verdict.Reconnect).reason)
    }

    @Test
    fun `monitor validates burst speedup after reconnect and allows further recoveries`() {
        val monitor = LowSpeedMonitor()
        var now = 1_000_000_000L
        var bytes = 0L
        val total = 10L * 1024 * 1024
        monitor.beginAttempt(now, bytes)

        // Burst then collapse -> reconnect #1
        now += 1_000_000_000L
        bytes += 2L * 1024 * 1024
        monitor.sample(now, bytes, total - bytes)
        now += 1_000_000_000L
        bytes += 20L * 1024
        monitor.sample(now, bytes, total - bytes)
        now += 1_000_000_000L
        bytes += 20L * 1024
        assertTrue(monitor.sample(now, bytes, total - bytes) is LowSpeedMonitor.Verdict.Reconnect)

        // Fresh connection bursts to 2 MB/s -> validated speedup!
        monitor.beginAttempt(now, bytes)
        now += 1_000_000_000L
        bytes += 2L * 1024 * 1024
        assertEquals(LowSpeedMonitor.Verdict.KeepReading, monitor.sample(now, bytes, total - bytes))
        assertTrue("fresh burst must validate speedup", monitor.consumeValidatedSpeedup())
        assertFalse("flag should be consumed once", monitor.consumeValidatedSpeedup())

        // Collapses again -> reconnect #2 is still allowed
        now += 1_000_000_000L
        bytes += 20L * 1024
        monitor.sample(now, bytes, total - bytes)
        now += 1_000_000_000L
        bytes += 20L * 1024
        val second = monitor.sample(now, bytes, total - bytes)
        assertTrue(second is LowSpeedMonitor.Verdict.Reconnect)
        assertEquals(2, (second as LowSpeedMonitor.Verdict.Reconnect).attempt)
    }

    @Test
    fun `monitor settles without churning when fresh connection shows no improvement`() {
        val monitor = LowSpeedMonitor()
        var now = 1_000_000_000L
        var bytes = 0L
        val total = 4L * 1024 * 1024
        monitor.beginAttempt(now, bytes)

        // Sustained 30 KB/s -> reconnect #1
        repeat(4) {
            now += 1_000_000_000L
            bytes += 30L * 1024
            assertEquals(LowSpeedMonitor.Verdict.KeepReading, monitor.sample(now, bytes, total - bytes))
        }
        now += 1_000_000_000L
        bytes += 30L * 1024
        assertTrue(monitor.sample(now, bytes, total - bytes) is LowSpeedMonitor.Verdict.Reconnect)

        // Fresh connection is ALSO 30 KB/s -> settles on next trigger instead of reconnecting again
        monitor.beginAttempt(now, bytes)
        repeat(4) {
            now += 1_000_000_000L
            bytes += 30L * 1024
            assertEquals(LowSpeedMonitor.Verdict.KeepReading, monitor.sample(now, bytes, total - bytes))
        }
        now += 1_000_000_000L
        bytes += 30L * 1024
        assertEquals(LowSpeedMonitor.Verdict.SettledNoImprovement, monitor.sample(now, bytes, total - bytes))
        assertEquals(1, monitor.reconnectCount)
        assertFalse(monitor.consumeValidatedSpeedup())

        // Further slow ticks keep reading silently
        repeat(5) {
            now += 1_000_000_000L
            bytes += 30L * 1024
            assertEquals(LowSpeedMonitor.Verdict.KeepReading, monitor.sample(now, bytes, total - bytes))
        }
        assertEquals(1, monitor.reconnectCount)
    }

    @Test
    fun `monitor skips reconnect when remaining bytes are small or paused`() {
        val monitor = LowSpeedMonitor()
        var now = 1_000_000_000L
        var bytes = 0L
        monitor.beginAttempt(now, bytes)

        repeat(6) {
            now += 1_000_000_000L
            bytes += 1024L
            // Only 40 KB left -> never reconnect
            assertEquals(LowSpeedMonitor.Verdict.KeepReading, monitor.sample(now, bytes, 40L * 1024))
        }

        // pauseTick resets streaks
        now += 1_000_000_000L
        monitor.pauseTick(now, bytes)
        now += 1_000_000_000L
        assertEquals(LowSpeedMonitor.Verdict.KeepReading, monitor.sample(now, bytes, 1024L * 1024))
    }

    @Test
    fun `host throttle memory expires after ttl`() {
        var nowMs = 10_000L
        val memory = HostThrottleMemory(ttlMs = 60_000L, clockMs = { nowMs })
        assertFalse(memory.isThrottled("i.pixiv.re"))

        memory.markThrottled("I.PIXIV.RE")
        assertTrue(memory.isThrottled("i.pixiv.re"))

        nowMs += 59_999L
        assertTrue(memory.isThrottled("i.pixiv.re"))

        nowMs += 1L
        assertFalse(memory.isThrottled("i.pixiv.re"))
    }

    // ---------- End-to-end MockWebServer tests ----------

    @Test
    fun `throttled single-stream transfer reconnects on a fresh TCP socket and marks throttled host`() = runBlocking {
        val payload = ByteArray(512 * 1024) { (it % 251).toByte() }
        val etag = "\"mirror-v1\""
        val recorded = CopyOnWriteArrayList<RecordedRequest>()
        val memory = HostThrottleMemory()

        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    recorded += request
                    val range = request.getHeader("Range")
                    if (range == null) {
                        // Initial connection throttles at ~16 KB/s (well below 64 KB/s floor)
                        return MockResponse()
                            .setResponseCode(200)
                            .setHeader("Accept-Ranges", "bytes")
                            .setHeader("ETag", etag)
                            .setBody(Buffer().write(payload))
                            .throttleBody(4 * 1024, 250, TimeUnit.MILLISECONDS)
                    }
                    val (start, end) = range.removePrefix("bytes=").split("-").map(String::toInt)
                    return MockResponse()
                        .setResponseCode(206)
                        .setHeader("Accept-Ranges", "bytes")
                        .setHeader("ETag", etag)
                        .setHeader("Content-Range", "bytes $start-$end/${payload.size}")
                        .setBody(Buffer().write(payload, start, end - start + 1))
                }
            }
            val client = OkHttpClient.Builder()
                .protocols(listOf(Protocol.HTTP_1_1))
                .readTimeout(5, TimeUnit.SECONDS)
                .build()
            val url = server.url("/img-original/1480_p0.jpg")
            val request = Request.Builder().url(url).build()
            val output = temp.newFile("single_reconnect.jpg")
            val call = client.newCall(request)
            call.execute().use { response ->
                val transfer = ParallelRangeTransfer.from(
                    client = client,
                    response = response,
                    directConnect = true,
                    maxSlices = 1,
                    lowSpeedPolicy = fastPolicy,
                    hostThrottleMemory = memory,
                )!!
                transfer.writeDownload(call, response, output) { _, _ -> }
                assertTrue("must trigger at least one low-speed reconnect", transfer.lowSpeedReconnectCount >= 1)
            }

            assertArrayEquals(payload, output.readBytes())
            assertEquals(2, recorded.size)
            val recoveryReq = recorded[1]
            assertTrue("recovery request must carry Range header", recoveryReq.getHeader("Range") != null)
            assertEquals("close", recoveryReq.getHeader("Connection"))
            assertEquals("recovery MUST use a brand-new TCP connection", 0, recoveryReq.sequenceNumber)
            assertTrue("verified burst recovery must remember throttled host", memory.isThrottled(url.host))

            // Second transfer to the same host uses fresh TCP sockets for Range slices immediately.
            recorded.clear()
            val output2 = temp.newFile("second_after_throttle.jpg")
            val call2 = client.newCall(request)
            call2.execute().use { response2 ->
                val transfer2 = ParallelRangeTransfer.from(
                    client = client,
                    response = response2,
                    directConnect = true,
                    maxSlices = 2,
                    lowSpeedPolicy = fastPolicy,
                    hostThrottleMemory = memory,
                )!!
                transfer2.writeDownload(call2, response2, output2) { _, _ -> }
            }
            assertArrayEquals(payload, output2.readBytes())
            val secondRangeReq = recorded.first { it.getHeader("Range") != null }
            assertEquals("close", secondRangeReq.getHeader("Connection"))
            assertEquals("throttled host slice must bypass pooled keep-alive sockets", 0, secondRangeReq.sequenceNumber)
        }
    }

    @Test
    fun `four-way transfer falls back cleanly to original stream when mirror ignores Range`() = runBlocking {
        val payload = ByteArray(1024 * 1024 + 17) { (it % 251).toByte() }
        val rangeRequests = AtomicInteger(0)

        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.getHeader("Range") != null) rangeRequests.incrementAndGet()
                    // Mirror advertises Accept-Ranges: bytes (proxied from origin) but ignores Range
                    return MockResponse()
                        .setResponseCode(200)
                        .setHeader("Accept-Ranges", "bytes")
                        .setHeader("ETag", "\"mirror-no-range\"")
                        .setBody(Buffer().write(payload))
                }
            }
            val client = OkHttpClient.Builder()
                .protocols(listOf(Protocol.HTTP_1_1))
                .readTimeout(5, TimeUnit.SECONDS)
                .build()
            val request = Request.Builder().url(server.url("/img-original/no_range_4way.jpg")).build()
            val output = temp.newFile("no_range_4way.jpg")
            val call = client.newCall(request)
            call.execute().use { response ->
                val transfer = ParallelRangeTransfer.from(
                    client = client,
                    response = response,
                    directConnect = true,
                    maxSlices = 4,
                    lowSpeedPolicy = fastPolicy,
                )!!
                transfer.writeDownload(call, response, output) { _, _ -> }
            }

            assertArrayEquals(payload, output.readBytes())
            assertTrue("should have attempted Range slices before falling back", rangeRequests.get() >= 1)
        }
    }

    @Test
    fun `genuinely slow server probes fresh connection once and settles without churning`() = runBlocking {
        val payload = ByteArray(300 * 1024) { (it % 251).toByte() }
        val etag = "\"slow-isp\""
        val memory = HostThrottleMemory()

        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val range = request.getHeader("Range")
                    if (range == null) {
                        return MockResponse()
                            .setResponseCode(200)
                            .setHeader("Accept-Ranges", "bytes")
                            .setHeader("ETag", etag)
                            .setBody(Buffer().write(payload))
                            .throttleBody(4 * 1024, 200, TimeUnit.MILLISECONDS)
                    }
                    val (start, end) = range.removePrefix("bytes=").split("-").map(String::toInt)
                    return MockResponse()
                        .setResponseCode(206)
                        .setHeader("Accept-Ranges", "bytes")
                        .setHeader("ETag", etag)
                        .setHeader("Content-Range", "bytes $start-$end/${payload.size}")
                        .setBody(Buffer().write(payload, start, end - start + 1))
                        // Fresh connection is ALSO slow (~20 KB/s) -> must settle after 1 reconnect
                        .throttleBody(4 * 1024, 200, TimeUnit.MILLISECONDS)
                }
            }
            val client = OkHttpClient.Builder()
                .protocols(listOf(Protocol.HTTP_1_1))
                .readTimeout(5, TimeUnit.SECONDS)
                .build()
            val url = server.url("/img-original/slow_isp.jpg")
            val request = Request.Builder().url(url).build()
            val output = temp.newFile("slow_isp.jpg")
            val call = client.newCall(request)
            val policy = fastPolicy.copy(
                sampleIntervalMs = 60L,
                floorRateBps = 48L * 1024,
                minRemainingBytes = 32L * 1024,
            )
            call.execute().use { response ->
                val transfer = ParallelRangeTransfer.from(
                    client = client,
                    response = response,
                    directConnect = true,
                    maxSlices = 1,
                    lowSpeedPolicy = policy,
                    hostThrottleMemory = memory,
                )!!
                transfer.writeDownload(call, response, output) { _, _ -> }
                assertEquals("must stop after 1 unhelpful reconnect", 1, transfer.lowSpeedReconnectCount)
            }
            assertArrayEquals(payload, output.readBytes())
            assertFalse("unimproved slow server must NOT be flagged as per-connection throttled", memory.isThrottled(url.host))
        }
    }
}
