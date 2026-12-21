package ceui.pixiv.download

import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OriginalImageEdgeJumpTest {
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
