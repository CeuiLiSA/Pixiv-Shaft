package ceui.lisa.http

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import okio.BufferedSink
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CronetInterceptorBufferTest {

    @Test
    fun appendCopiesDirectBufferBytesWithoutOverflow() {
        val out = Buffer()
        val payload = byteArrayOf(1, 2, 3, 4, 5)
        val src = ByteBuffer.allocateDirect(payload.size)
        src.put(payload)
        assertTrue(CronetInterceptor.appendResponseBytes(out, src, 16))
        assertArrayEquals(payload, out.snapshot().toByteArray())
        assertEquals(0, src.position())
        assertEquals(src.capacity(), src.limit())
    }

    @Test
    fun appendAllowsWritingUpToTheLimit() {
        val out = Buffer()
        val first = byteArrayOf(1, 2, 3, 4)
        val second = byteArrayOf(5, 6, 7, 8)
        assertTrue(appendHeap(out, first, 8))
        assertTrue(appendHeap(out, second, 8))
        assertEquals(8, out.size)
        assertArrayEquals(first + second, out.snapshot().toByteArray())
    }

    @Test
    fun appendRejectsBytesThatWouldExceedTheLimit() {
        val out = Buffer()
        assertTrue(appendHeap(out, ByteArray(10) { 1 }, 16))
        val leftover = ByteBuffer.wrap(ByteArray(7) { 2 })
        leftover.position(7)
        assertFalse(CronetInterceptor.appendResponseBytes(out, leftover, 16))
        assertEquals(10, out.size)
        assertArrayEquals(ByteArray(10) { 1 }, out.snapshot().toByteArray())
        // Failed append must not clear the Cronet buffer (flip only).
        assertEquals(0, leftover.position())
        assertEquals(7, leftover.limit())
    }

    @Test
    fun bodyOfHandsTheBufferToTheResponseSource() {
        val payload = ByteArray(100) { it.toByte() }
        val buffer = Buffer().write(payload)
        val body = CronetInterceptor.bodyOf(buffer, "application/json".toMediaType())
        assertEquals(payload.size.toLong(), body.contentLength())
        assertEquals("application/json", body.contentType().toString())
        assertArrayEquals(payload, body.bytes())
    }

    @Test
    fun publishedLimitMatchesTenMegabytes() {
        assertEquals(10 * 1024 * 1024, CronetInterceptor.maxResponseBytes())
    }

    @Test
    fun largeOrUnknownLengthUploadSpoolsToTempFileAndCleansUpOnFailure() {
        assertFalse(CronetInterceptor.shouldSpoolUploadToFile(0L))
        assertFalse(CronetInterceptor.shouldSpoolUploadToFile(1024L * 1024L))
        assertFalse(CronetInterceptor.shouldSpoolUploadToFile(2L * 1024L * 1024L))
        assertTrue(CronetInterceptor.shouldSpoolUploadToFile(2L * 1024L * 1024L + 1L))
        assertTrue(CronetInterceptor.shouldSpoolUploadToFile(-1L))

        val dir = Files.createTempDirectory("cronet_spool_test").toFile()
        try {
            val data = "hello-multipart-upload".toByteArray()
            val body = data.toRequestBody("application/octet-stream".toMediaType())
            val spooled = CronetInterceptor.spoolRequestBodyToTempFile(body, dir)
            try {
                assertTrue(spooled.exists())
                assertArrayEquals(data, spooled.readBytes())
            } finally {
                spooled.delete()
            }

            val failingBody = object : RequestBody() {
                override fun contentType() = "application/octet-stream".toMediaType()
                override fun writeTo(sink: BufferedSink) {
                    sink.writeUtf8("partial")
                    throw IOException("disk abort")
                }
            }
            var threw = false
            try {
                CronetInterceptor.spoolRequestBodyToTempFile(failingBody, dir)
            } catch (_: IOException) {
                threw = true
            }
            assertTrue(threw)
            assertEquals(0, dir.listFiles()?.size ?: 0)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun pruneStaleUploadSpoolsDeletesExpiredCronetTempsOnly() {
        val dir = Files.createTempDirectory("cronet_spool_prune_test").toFile()
        try {
            val nowMs = 1_700_000_000_000L
            val expired = File(dir, "cronet_upload_old.tmp").apply {
                writeText("old")
                setLastModified(nowMs - 2L * 60L * 60L * 1000L)
            }
            val recent = File(dir, "cronet_upload_recent.tmp").apply {
                writeText("new")
                setLastModified(nowMs - 10L * 60L * 1000L)
            }
            val unrelated = File(dir, "keep_me.tmp").apply {
                writeText("other")
                setLastModified(nowMs - 4L * 60L * 60L * 1000L)
            }

            CronetInterceptor.pruneStaleUploadSpools(dir, nowMs)

            assertFalse(expired.exists())
            assertTrue(recent.exists())
            assertTrue(unrelated.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun appendHeap(out: Buffer, payload: ByteArray, maxBytes: Int): Boolean {
        val src = ByteBuffer.wrap(payload)
        src.position(payload.size)
        return CronetInterceptor.appendResponseBytes(out, src, maxBytes)
    }
}
