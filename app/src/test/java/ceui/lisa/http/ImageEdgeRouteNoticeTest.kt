package ceui.lisa.http

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageEdgeRouteNoticeTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `trace starts at an idle window or after three seconds of continuous traffic`() = runTest {
        assertTrue(ImageEdgeRouteNotice.awaitIdleWindow { currentTime < 1_200L })
        assertEquals(1_200L, currentTime)
        assertFalse(ImageEdgeRouteNotice.awaitIdleWindow { true })
        assertEquals(4_200L, currentTime)
    }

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
