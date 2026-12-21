package ceui.lisa.http

/** Short-lived, per-edge memory for consecutive first-response-header timeouts. */
internal class ImageHeaderBackoff(private val clockMs: () -> Long) {
    private data class State(val failures: Int, val untilMs: Long)

    private val states = mutableMapOf<String, State>()

    @Synchronized
    fun timedOut(ip: String): Boolean {
        val now = clockMs()
        states.entries.removeAll { it.value.untilMs <= now }
        val previous = states[ip]
        if (previous?.failures == 2) return false
        val failures = (previous?.failures ?: 0) + 1
        states[ip] = State(failures, now + COOLDOWN_MS)
        return failures == 2
    }

    @Synchronized
    fun receivedHeaders(ip: String) {
        if (!isCooling(ip)) states.remove(ip)
    }

    @Synchronized
    fun isCooling(ip: String): Boolean =
        states[ip]?.let { it.failures == 2 && clockMs() < it.untilMs } == true

    companion object {
        private const val COOLDOWN_MS = 30_000L
    }
}
