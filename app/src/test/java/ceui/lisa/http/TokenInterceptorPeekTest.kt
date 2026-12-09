package ceui.lisa.http

import java.io.IOException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TokenInterceptorPeekTest {

    @Test
    fun peekErrorBodyReturnsNullWhenBodyIsMissing() {
        val response = Response.Builder()
            .request(Request.Builder().url("https://app-api.pixiv.net/v1/test").build())
            .protocol(Protocol.HTTP_1_1)
            .code(400)
            .message("Bad Request")
            .build()
        assertNull(TokenInterceptor.peekErrorBody(response))
    }

    @Test
    fun peekErrorBodyIsBoundedAndPreservesOriginalResponseBody() {
        val totalBytes = (TokenInterceptor.TOKEN_ERROR_PEEK_BYTES * 8).toInt()
        val payload = "A".repeat(totalBytes)
        val response = Response.Builder()
            .request(Request.Builder().url("https://app-api.pixiv.net/v1/test").build())
            .protocol(Protocol.HTTP_1_1)
            .code(400)
            .message("Bad Request")
            .body(payload.toResponseBody("application/json".toMediaType()))
            .build()

        val peeked = TokenInterceptor.peekErrorBody(response)
        assertEquals(TokenInterceptor.TOKEN_ERROR_PEEK_BYTES.toInt(), peeked?.length)
        assertEquals(payload, response.body?.string())
    }

    @Test
    fun peekErrorBodyReturnsNullOnReadError() {
        val failingBody = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long = throw IOException("boom")
            override fun timeout(): Timeout = Timeout.NONE
            override fun close() = Unit
        }.buffer().asResponseBody("application/json".toMediaType(), 16)

        val response = Response.Builder()
            .request(Request.Builder().url("https://app-api.pixiv.net/v1/test").build())
            .protocol(Protocol.HTTP_1_1)
            .code(400)
            .message("Bad Request")
            .body(failingBody)
            .build()

        assertNull(TokenInterceptor.peekErrorBody(response))
        assertTrue(response.body != null)
    }
}
