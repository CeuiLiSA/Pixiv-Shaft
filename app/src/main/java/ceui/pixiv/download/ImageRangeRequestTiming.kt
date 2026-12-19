package ceui.pixiv.download

import java.util.concurrent.atomic.AtomicReference
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Request

/** Per-call deadline. The response-header budget starts only after the request headers are sent. */
internal class ImageRangeRequestTiming(
    initial: Phase = Phase.CONNECT,
    private val onRequestSent: (() -> Unit)? = null,
) {
    enum class Phase(val timeoutMillis: Long) {
        CONNECT(4_000),
        HEADERS(ImageHeaderHedgeCall.HEADER_STALL_MS),
        BODY(0),
    }

    data class Deadline(val phase: Phase, val atNs: Long, val expired: Boolean = false)

    private val deadline = AtomicReference(nextDeadline(initial))
    val current: Deadline get() = deadline.get()

    fun bodyProgress() {
        deadline.updateAndGet { if (it.expired || it.phase == Phase.BODY) it else nextDeadline(Phase.BODY) }
    }

    fun expire(expected: Deadline): Boolean =
        deadline.compareAndSet(expected, expected.copy(expired = true))

    private fun requestSent() {
        while (true) {
            val current = deadline.get()
            if (current.phase != Phase.CONNECT || current.expired) return
            if (deadline.compareAndSet(current, nextDeadline(Phase.HEADERS))) {
                onRequestSent?.invoke()
                return
            }
        }
    }

    private fun nextDeadline(phase: Phase) = Deadline(phase, System.nanoTime() + phase.timeoutMillis * 1_000_000)

    companion object {
        @JvmField
        val LISTENER = object : EventListener() {
            override fun requestHeadersEnd(call: Call, request: Request) = markRequestSent(call)
        }

        fun markRequestSent(call: Call) {
            call.request().tag(ImageRangeRequestTiming::class.java)?.requestSent()
        }
    }
}
