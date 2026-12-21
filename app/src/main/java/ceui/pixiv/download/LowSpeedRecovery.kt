package ceui.pixiv.download

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Implemented by [Call.Factory] wrappers that can expose an unpooled fresh-connection factory
 * while keeping the same DNS, TLS, proxy, and interceptor configuration.
 */
internal interface FreshConnectionCapable {
    fun freshConnectionFactory(): Call.Factory
}

/**
 * Stateless helpers for obtaining a guaranteed brand-new TCP/TLS connection in OkHttp.
 *
 * Combining an empty [ConnectionPool] (`maxIdleConnections = 0`) with `Connection: close`
 * ensures a low-speed recovery request neither inherits a throttled idle keep-alive socket
 * nor leaves a throttled socket parked in the shared pool for later requests.
 */
internal object FreshConnectionFactory {
    fun of(factory: Call.Factory): Call.Factory = when (factory) {
        is OkHttpClient -> factory.newBuilder()
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .build()
        is FreshConnectionCapable -> factory.freshConnectionFactory()
        else -> factory
    }

    fun markFreshRequest(builder: Request.Builder): Request.Builder =
        builder.header("Connection", "close")
}

/**
 * Instance-scoped short-lived memory of hosts that recently proved per-connection throttling
 * (a fresh TCP connection restored burst throughput after a speed collapse).
 *
 * While a host is remembered within [ttlMs], subsequent downloads and Range slices to that host
 * bypass pooled keep-alive sockets directly so later items in a batch do not inherit depleted
 * per-connection rate-limit buckets.
 */
internal class HostThrottleMemory(
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val throttledUntilMs = ConcurrentHashMap<String, Long>()

    fun markThrottled(host: String) {
        val key = normalizeHost(host) ?: return
        throttledUntilMs[key] = clockMs() + ttlMs
    }

    fun isThrottled(host: String): Boolean {
        val key = normalizeHost(host) ?: return false
        val expiresAt = throttledUntilMs[key] ?: return false
        val now = clockMs()
        if (now >= expiresAt) {
            throttledUntilMs.remove(key, expiresAt)
            return false
        }
        return true
    }

    fun clear() {
        throttledUntilMs.clear()
    }

    private fun normalizeHost(host: String): String? =
        host.trim().takeIf { it.isNotEmpty() }?.lowercase(Locale.US)

    companion object {
        const val DEFAULT_TTL_MS = 60_000L
    }
}

internal data class LowSpeedPolicy(
    val sampleIntervalMs: Long = 1_000L,
    val warmupSamples: Int = 2,
    val burstPeakMinRateBps: Long = 192L * 1024,
    val burstDropPercent: Long = 25L,
    val burstCollapseCeilingBps: Long = 128L * 1024,
    val burstSlowStreak: Int = 2,
    val floorRateBps: Long = 64L * 1024,
    val floorSlowStreak: Int = 3,
    val minRemainingBytes: Long = 64L * 1024,
    val maxReconnects: Int = 6,
    val maxUnhelpfulReconnects: Int = 1,
    val recoveryMinSpeedupFactor: Long = 2L,
    val recoveryMinBurstBps: Long = 128L * 1024,
    val minValidatedFinishBytes: Long = 32L * 1024,
)

/**
 * Per-stream throughput state machine for detecting per-connection burst collapse or sustained
 * throttling and self-validating whether reconnecting on a fresh TCP socket actually helped.
 */
internal class LowSpeedMonitor(
    private val policy: LowSpeedPolicy = LowSpeedPolicy(),
) {
    sealed interface Verdict {
        data object KeepReading : Verdict

        data class Reconnect(
            val reason: String,
            val rateBps: Long,
            val peakRateBps: Long,
            val attempt: Int,
        ) : Verdict

        data object SettledNoImprovement : Verdict
    }

    private var attemptStartNs = 0L
    private var attemptStartBytes = 0L
    private var lastAtNs = 0L
    private var lastBytes = 0L
    private var samples = 0
    private var peakRateBps = 0L
    private var burstSlowStreak = 0
    private var floorSlowStreak = 0

    private var reconnectsUsed = 0
    private var unhelpfulReconnects = 0
    private var pendingValidationBaselineBps: Long? = null
    private var validatedSpeedupPending = false
    private var settled = false

    val reconnectCount: Int get() = reconnectsUsed

    fun beginAttempt(nowNs: Long, currentBytes: Long) {
        attemptStartNs = nowNs
        attemptStartBytes = currentBytes
        lastAtNs = nowNs
        lastBytes = currentBytes
        samples = 0
        peakRateBps = 0L
        burstSlowStreak = 0
        floorSlowStreak = 0
    }

    fun pauseTick(nowNs: Long, currentBytes: Long) {
        lastAtNs = nowNs
        lastBytes = currentBytes
        burstSlowStreak = 0
        floorSlowStreak = 0
    }

    fun sample(nowNs: Long, currentBytes: Long, remainingBytes: Long): Verdict {
        val elapsedNs = (nowNs - lastAtNs).coerceAtLeast(1_000_000L)
        val deltaBytes = (currentBytes - lastBytes).coerceAtLeast(0L)
        val rateBps = deltaBytes * 1_000_000_000L / elapsedNs
        lastAtNs = nowNs
        lastBytes = currentBytes
        samples++
        if (rateBps > peakRateBps) peakRateBps = rateBps

        validateSpeedupIfReached(peakRateBps)

        if (settled || remainingBytes <= policy.minRemainingBytes) {
            return Verdict.KeepReading
        }
        if (reconnectsUsed >= policy.maxReconnects || unhelpfulReconnects >= policy.maxUnhelpfulReconnects) {
            return Verdict.KeepReading
        }

        val burstCollapsed = peakRateBps >= policy.burstPeakMinRateBps &&
            rateBps * 100L <= peakRateBps * policy.burstDropPercent &&
            rateBps < policy.burstCollapseCeilingBps
        burstSlowStreak = if (burstCollapsed) burstSlowStreak + 1 else 0

        val floorSlow = samples > policy.warmupSamples && rateBps < policy.floorRateBps
        floorSlowStreak = if (floorSlow) floorSlowStreak + 1 else 0

        val reason = when {
            burstSlowStreak >= policy.burstSlowStreak -> "burst_collapse"
            floorSlowStreak >= policy.floorSlowStreak -> "sustained_low_speed"
            else -> return Verdict.KeepReading
        }

        if (pendingValidationBaselineBps != null) {
            pendingValidationBaselineBps = null
            unhelpfulReconnects++
            if (unhelpfulReconnects >= policy.maxUnhelpfulReconnects) {
                settled = true
                return Verdict.SettledNoImprovement
            }
        }

        reconnectsUsed++
        pendingValidationBaselineBps = rateBps.coerceAtLeast(1L)
        return Verdict.Reconnect(
            reason = reason,
            rateBps = rateBps,
            peakRateBps = peakRateBps,
            attempt = reconnectsUsed,
        )
    }

    fun onAttemptFinished(nowNs: Long, currentBytes: Long): Boolean {
        val transferred = (currentBytes - attemptStartBytes).coerceAtLeast(0L)
        if (transferred >= policy.minValidatedFinishBytes) {
            val elapsedNs = (nowNs - attemptStartNs).coerceAtLeast(1_000_000L)
            val averageRateBps = transferred * 1_000_000_000L / elapsedNs
            validateSpeedupIfReached(maxOf(peakRateBps, averageRateBps))
        }
        return consumeValidatedSpeedup()
    }

    fun consumeValidatedSpeedup(): Boolean {
        if (!validatedSpeedupPending) return false
        validatedSpeedupPending = false
        return true
    }

    private fun validateSpeedupIfReached(observedRateBps: Long) {
        val baseline = pendingValidationBaselineBps ?: return
        val needed = maxOf(
            baseline * policy.recoveryMinSpeedupFactor,
            policy.recoveryMinBurstBps,
        )
        if (observedRateBps >= needed) {
            pendingValidationBaselineBps = null
            unhelpfulReconnects = 0
            validatedSpeedupPending = true
        }
    }
}
