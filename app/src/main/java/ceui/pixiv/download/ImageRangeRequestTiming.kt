package ceui.pixiv.download

import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Request

/** Setup and header deadlines. Header timing starts when the request headers have been sent. */
internal class ImageRangeRequestTiming(
    private val onRequestSent: (() -> Unit)? = null,
) {
    enum class Phase(val timeoutMillis: Long) {
        CONNECT(4_000),
        HEADERS(ImageHeaderHedgeCall.HEADER_STALL_MS),
        BODY(0),
    }

    data class Deadline(val phase: Phase, val atNs: Long, val expired: Boolean = false)

    private val deadline = AtomicReference(nextDeadline(Phase.CONNECT))
    private val phaseChanged = Channel<Unit>(Channel.CONFLATED)
    val current: Deadline get() = deadline.get()

    fun responseReceived() {
        val previous = deadline.getAndUpdate { if (it.expired || it.phase == Phase.BODY) it else nextDeadline(Phase.BODY) }
        if (!previous.expired && previous.phase != Phase.BODY) phaseChanged.trySend(Unit)
    }

    suspend fun awaitPhaseChange(timeoutMillis: Long) = withTimeoutOrNull(timeoutMillis) { phaseChanged.receive() }

    fun expire(expected: Deadline): Boolean =
        deadline.compareAndSet(expected, expected.copy(expired = true))

    private fun requestSent() {
        while (true) {
            val current = deadline.get()
            if (current.phase != Phase.CONNECT || current.expired) return
            if (deadline.compareAndSet(current, nextDeadline(Phase.HEADERS))) {
                phaseChanged.trySend(Unit)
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
