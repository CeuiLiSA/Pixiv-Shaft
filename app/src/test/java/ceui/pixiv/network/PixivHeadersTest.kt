package ceui.pixiv.network

import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PixivHeadersTest {

    private val hashSecret = "28c1fdd170a5204386cb1313c7077b34f83e4aaf4aa829ce78c231e05b0bae2c"
    private val isoTimeRegex = Regex("""^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(Z|[+-]\d{2}:\d{2})$""")
    private val md5HexRegex = Regex("""^[0-9a-f]{32}$""")

    @Test
    fun `build formats UTC and offset time zones and computes matching MD5 hash`() {
        val instant = Instant.parse("2026-12-02T08:57:14.987Z")
        val expectedByZone = listOf(
            "UTC" to "2026-12-02T08:57:14Z",
            "Asia/Shanghai" to "2026-12-02T16:57:14+08:00",
            "Asia/Tokyo" to "2026-12-02T17:57:14+09:00",
            "America/New_York" to "2026-12-02T03:57:14-05:00",
            "Asia/Kolkata" to "2026-12-02T14:27:14+05:30",
        )

        for ((zoneId, expectedTime) in expectedByZone) {
            val nonce = RequestNonce.build(ZonedDateTime.ofInstant(instant, ZoneId.of(zoneId)))
            assertEquals("zone=$zoneId", expectedTime, nonce.xClientTime)
            assertEquals("zone=$zoneId", md5("$expectedTime$hashSecret"), nonce.xClientHash)
            assertTrue(md5HexRegex.matches(nonce.xClientHash))
        }
    }

    @Test
    fun `build uses ASCII digits and ISO year regardless of default Locale`() {
        val originalLocale = Locale.getDefault()
        val fixedTime = ZonedDateTime.of(2026, 12, 2, 16, 57, 14, 0, ZoneOffset.ofHours(8))
        try {
            for (tag in listOf("ar-EG", "fa-IR", "th-TH-u-ca-buddhist")) {
                Locale.setDefault(Locale.forLanguageTag(tag))
                val nonce = RequestNonce.build(fixedTime)
                assertEquals("locale=$tag", "2026-12-02T16:57:14+08:00", nonce.xClientTime)
                assertEquals(
                    "locale=$tag",
                    md5("2026-12-02T16:57:14+08:00$hashSecret"),
                    nonce.xClientHash,
                )
            }
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun `build reflects dynamic system default TimeZone changes`() {
        val originalZone = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
            val tokyoNonce = RequestNonce.build()
            assertTrue(isoTimeRegex.matches(tokyoNonce.xClientTime))
            assertTrue("expected +09:00 but was ${tokyoNonce.xClientTime}", tokyoNonce.xClientTime.endsWith("+09:00"))

            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            val utcNonce = RequestNonce.build()
            assertTrue(isoTimeRegex.matches(utcNonce.xClientTime))
            assertTrue("expected Z but was ${utcNonce.xClientTime}", utcNonce.xClientTime.endsWith("Z"))
        } finally {
            TimeZone.setDefault(originalZone)
        }
    }

    @Test
    fun `concurrent build produces valid timestamps and hashes without exceptions`() {
        val threadCount = 16
        val iterationsPerThread = 500
        val executor = Executors.newFixedThreadPool(threadCount)
        val ready = CountDownLatch(threadCount)
        val start = CountDownLatch(1)

        try {
            val beforeEpochSec = Instant.now().epochSecond
            val futures = (0 until threadCount).map {
                executor.submit(
                    Callable {
                        ready.countDown()
                        assertTrue(start.await(10, TimeUnit.SECONDS))
                        repeat(iterationsPerThread) {
                            val nonce = RequestNonce.build()
                            assertTrue("invalid xClientTime: ${nonce.xClientTime}", isoTimeRegex.matches(nonce.xClientTime))
                            assertTrue("invalid xClientHash: ${nonce.xClientHash}", md5HexRegex.matches(nonce.xClientHash))
                            assertEquals(md5("${nonce.xClientTime}$hashSecret"), nonce.xClientHash)
                            ZonedDateTime.parse(nonce.xClientTime, DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                        }
                    },
                )
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS))
            start.countDown()

            futures.forEach { it.get(30, TimeUnit.SECONDS) }
            val afterEpochSec = Instant.now().epochSecond
            val finalNonce = RequestNonce.build()
            val parsedEpochSec = ZonedDateTime.parse(finalNonce.xClientTime, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toEpochSecond()
            assertTrue(parsedEpochSec in (beforeEpochSec - 1)..(afterEpochSec + 1))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `concurrent build with distinct instants never leaks fields across threads`() {
        val zones = listOf(
            ZoneOffset.UTC to "Z",
            ZoneOffset.ofHours(8) to "+08:00",
            ZoneOffset.ofHours(9) to "+09:00",
            ZoneOffset.ofHours(-5) to "-05:00",
            ZoneOffset.ofHoursMinutes(5, 30) to "+05:30",
            ZoneOffset.ofHoursMinutes(-3, -30) to "-03:30",
        )
        val threadCount = 16
        val iterationsPerThread = 500
        val executor = Executors.newFixedThreadPool(threadCount)
        val ready = CountDownLatch(threadCount)
        val start = CountDownLatch(1)

        try {
            val futures = (0 until threadCount).map { worker ->
                executor.submit(
                    Callable {
                        val (offset, suffix) = zones[worker % zones.size]
                        ready.countDown()
                        assertTrue(start.await(10, TimeUnit.SECONDS))
                        for (i in 0 until iterationsPerThread) {
                            val year = 2000 + worker * 2 + (i % 2)
                            val month = (i % 12) + 1
                            val day = (i % 28) + 1
                            val hour = (worker + i) % 24
                            val minute = (worker * 3 + i) % 60
                            val second = i % 60
                            val input = ZonedDateTime.of(year, month, day, hour, minute, second, 0, offset)
                            val expectedTime = String.format(
                                Locale.US,
                                "%04d-%02d-%02dT%02d:%02d:%02d%s",
                                year,
                                month,
                                day,
                                hour,
                                minute,
                                second,
                                suffix,
                            )

                            val nonce = RequestNonce.build(input)
                            assertEquals(expectedTime, nonce.xClientTime)
                            assertEquals(md5("$expectedTime$hashSecret"), nonce.xClientHash)
                        }
                    },
                )
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS))
            start.countDown()

            futures.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }
    }
}
