package ceui.pixiv.download

import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OriginalImageEdgeJumpTest {
    @Test
    fun `split policy delays small images everywhere and avoids immediate proxy split for medium originals`() {
        val smallDirect = ParallelRangeTransfer.policyFor(128L * 1024, directConnect = true)
        assertEquals(ParallelRangeTransfer.STANDBY_TAIL_DELAY_MS, smallDirect.tailStartDelayMs)
        assertEquals(ParallelRangeTransfer.FOUR_WAY_MIN_BYTES, smallDirect.fourWayMinBytes)

        val mediumDirect = ParallelRangeTransfer.policyFor(1536L * 1024, directConnect = true)
        assertEquals(0L, mediumDirect.tailStartDelayMs)
        assertEquals(ParallelRangeTransfer.FOUR_WAY_MIN_BYTES, mediumDirect.fourWayMinBytes)

        val smallProxy = ParallelRangeTransfer.policyFor(128L * 1024, directConnect = false)
        assertEquals(ParallelRangeTransfer.STANDBY_TAIL_DELAY_MS, smallProxy.tailStartDelayMs)
        assertEquals(ParallelRangeTransfer.NON_DIRECT_FOUR_WAY_MIN_BYTES, smallProxy.fourWayMinBytes)

        val mediumProxy = ParallelRangeTransfer.policyFor(1536L * 1024, directConnect = false)
        assertEquals(ParallelRangeTransfer.NON_DIRECT_MEDIUM_TAIL_DELAY_MS, mediumProxy.tailStartDelayMs)
        assertEquals(ParallelRangeTransfer.NON_DIRECT_FOUR_WAY_MIN_BYTES, mediumProxy.fourWayMinBytes)

        val hugeProxy = ParallelRangeTransfer.policyFor(4L * 1024 * 1024, directConnect = false)
        assertEquals(0L, hugeProxy.tailStartDelayMs)
        assertEquals(ParallelRangeTransfer.NON_DIRECT_FOUR_WAY_MIN_BYTES, hugeProxy.fourWayMinBytes)
    }

    @Test
    fun `jump requires the same representation and an exact one-byte range`() {
        val response = Response.Builder()
            .request(Request.Builder().url("https://i.pximg.net/img-original/sample.png").build())
            .protocol(Protocol.HTTP_1_1)
            .code(206)
            .message("Partial Content")
            .header("ETag", "\"original\"")
            .header("Content-Range", "bytes 0-0/100")
            .build()

        assertTrue(ParallelRangeTransfer.matchesEdgeJumpProbe(response, "\"original\"", null, 100))
        assertFalse(ParallelRangeTransfer.matchesEdgeJumpProbe(response, "\"other\"", null, 100))
        assertFalse(ParallelRangeTransfer.matchesEdgeJumpProbe(response, "\"original\"", null, 101))
        assertFalse(
            ParallelRangeTransfer.matchesEdgeJumpProbe(
                response.newBuilder().header("Content-Range", "bytes 0-1/100").build(),
                "\"original\"",
                null,
                100,
            ),
        )
        assertFalse(
            ParallelRangeTransfer.matchesEdgeJumpProbe(response.newBuilder().code(200).build(), "\"original\"", null, 100),
        )
    }

    @Test
    fun `jump without a strong etag falls back to last modified`() {
        val lastModified = "Fri, 18 Dec 2026 07:01:38 GMT"
        val response = Response.Builder()
            .request(Request.Builder().url("https://i.pximg.net/img-original/sample.png").build())
            .protocol(Protocol.HTTP_1_1)
            .code(206)
            .message("Partial Content")
            .header("Last-Modified", lastModified)
            .header("Content-Range", "bytes 0-0/100")
            .build()

        assertTrue(ParallelRangeTransfer.matchesEdgeJumpProbe(response, null, lastModified, 100))
        assertFalse(ParallelRangeTransfer.matchesEdgeJumpProbe(response, null, "Fri, 18 Dec 2026 07:01:39 GMT", 100))
        assertFalse(ParallelRangeTransfer.matchesEdgeJumpProbe(response, null, null, 100))
        assertTrue(
            ParallelRangeTransfer.matchesEdgeJumpProbe(
                response.newBuilder().header("ETag", "\"original\"").build(),
                "\"original\"",
                lastModified,
                100,
            ),
        )
    }
}
