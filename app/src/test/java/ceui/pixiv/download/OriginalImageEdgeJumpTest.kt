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

        assertTrue(ParallelRangeTransfer.matchesEdgeJumpProbe(response, "\"original\"", 100))
        assertFalse(ParallelRangeTransfer.matchesEdgeJumpProbe(response, "\"other\"", 100))
        assertFalse(ParallelRangeTransfer.matchesEdgeJumpProbe(response, "\"original\"", 101))
        assertFalse(
            ParallelRangeTransfer.matchesEdgeJumpProbe(
                response.newBuilder().header("Content-Range", "bytes 0-1/100").build(),
                "\"original\"",
                100,
            ),
        )
        assertFalse(ParallelRangeTransfer.matchesEdgeJumpProbe(response.newBuilder().code(200).build(), "\"original\"", 100))
    }
}
