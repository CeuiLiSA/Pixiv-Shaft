package ceui.pixiv.imageloader

import java.io.FilterInputStream
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import okhttp3.Call

/** Shared by the original GET and its Range requests. A pause leaves their responses open. */
class ImageReadPause {
    private val lock = ReentrantLock()
    private val resumed = lock.newCondition()
    private val paused = MutableStateFlow(false)

    val isPaused: Boolean get() = paused.value

    internal fun setPaused(paused: Boolean) = lock.withLock {
        this.paused.value = paused
        if (!paused) resumed.signalAll()
    }

    internal suspend fun awaitResume() {
        paused.first { !it }
    }

    /** Gate for OkHttp's blocking reads. Cronet gates its native prefetch separately. */
    @Throws(InterruptedIOException::class)
    fun awaitRunning(call: Call) {
        if (!isPaused) return
        try {
            lock.withLock {
                while (isPaused) {
                    if (call.isCanceled()) throw InterruptedIOException("Image call canceled")
                    resumed.await(100, TimeUnit.MILLISECONDS)
                }
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("Image pause interrupted").apply { initCause(interrupted) }
        }
    }

    internal fun gate(input: InputStream, call: Call): InputStream = object : FilterInputStream(input) {
        override fun read(): Int {
            awaitRunning(call)
            return super.read()
        }

        override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
            awaitRunning(call)
            return super.read(buffer, offset, count)
        }
    }
}
