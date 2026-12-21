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

    @Volatile
    private var throttle: OriginalImageThrottle? = null

    @Volatile
    private var throttleOwner: String? = null

    val isPaused: Boolean get() = paused.value

    internal fun attachThrottle(owner: String, throttle: OriginalImageThrottle) {
        throttleOwner = owner
        this.throttle = throttle
    }

    /** 非视口原图在视口内原图下载期间被主动限速。 */
    fun isThrottled(): Boolean = throttle?.isThrottledFor(throttleOwner) == true

    /** 本次网络读取允许的字节数；限速时由共享令牌桶决定，可能为 0（需要等待）。 */
    fun acquireReadBudget(maxBytes: Int): Int = throttle?.takeBudget(throttleOwner, maxBytes) ?: maxBytes

    /** 限速时下一次读取前的等待毫秒数；未限速返回 0。 */
    fun nextReadDelayMs(): Long = throttle?.nextDelayMs(throttleOwner) ?: 0L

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
            val single = ByteArray(1)
            val count = read(single, 0, 1)
            return if (count == -1) -1 else single[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
            awaitRunning(call)
            if (count <= 0) return super.read(buffer, offset, count)
            var allowed = count
            while (true) {
                val budget = acquireReadBudget(allowed)
                if (budget > 0) {
                    allowed = budget
                    break
                }
                if (call.isCanceled()) throw InterruptedIOException("Image call canceled")
                try {
                    Thread.sleep(nextReadDelayMs().coerceAtLeast(10L))
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw InterruptedIOException("Image throttle interrupted").apply { initCause(interrupted) }
                }
                awaitRunning(call)
            }
            return super.read(buffer, offset, allowed)
        }
    }
}
