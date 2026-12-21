package ceui.lisa.core

import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.InputStream

/** Bounds the bytes held by concurrent Glide range transfers, including streams awaiting decode. */
internal class ImageRangeBufferPool(
    private val maxImageBytes: Int = 4 * 1024 * 1024,
    private val maxTotalBytes: Int = 16 * 1024 * 1024,
) {
    private var reservedBytes = 0

    @Synchronized
    fun tryAcquire(length: Long): Buffer? {
        if (length <= 0 || length > maxImageBytes || length > maxTotalBytes - reservedBytes) return null
        val size = length.toInt()
        val bytes = try {
            ByteArray(size)
        } catch (_: OutOfMemoryError) {
            return null
        }
        reservedBytes += size
        return Buffer(bytes)
    }

    @Synchronized
    private fun release(size: Int) {
        reservedBytes -= size
    }

    inner class Buffer internal constructor(bytes: ByteArray) : Closeable {
        private var storage: ByteArray? = bytes
        val bytes: ByteArray
            get() = checkNotNull(storage)

        fun openStream(): InputStream = object : ByteArrayInputStream(bytes) {
            override fun close() {
                buf = EMPTY
                this@Buffer.close()
            }
        }

        @Synchronized
        override fun close() {
            val size = storage?.size ?: return
            storage = null
            release(size)
        }
    }

    companion object {
        private val EMPTY = ByteArray(0)
    }
}
