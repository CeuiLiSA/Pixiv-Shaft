package ceui.lisa.http

import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageEdgeRouteNoticeTest {
    @Test
    fun `a rejected trace without Cloudflare headers suggests another origin`() {
        assertTrue(ImageEdgeRouteNotice.suggestsUnexpectedOrigin(trace(404, "Server" to "nginx")))
        assertTrue(ImageEdgeRouteNotice.suggestsUnexpectedOrigin(trace(403)))
    }

    @Test
    fun `Cloudflare errors and inconclusive trace responses do not show a warning`() {
        assertFalse(ImageEdgeRouteNotice.suggestsUnexpectedOrigin(trace(404, "CF-Ray" to "123-NRT")))
        assertFalse(ImageEdgeRouteNotice.suggestsUnexpectedOrigin(trace(403, "Server" to "cloudflare")))
        assertFalse(ImageEdgeRouteNotice.suggestsUnexpectedOrigin(trace(200)))
        assertFalse(ImageEdgeRouteNotice.suggestsUnexpectedOrigin(trace(302)))
        assertFalse(ImageEdgeRouteNotice.suggestsUnexpectedOrigin(trace(503)))
    }

    private fun trace(code: Int, vararg headers: Pair<String, String>): Response =
        Response.Builder()
            .request(Request.Builder().url("https://i.pximg.net/cdn-cgi/trace").build())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("test")
            .apply { headers.forEach { (name, value) -> header(name, value) } }
            .build()
}
