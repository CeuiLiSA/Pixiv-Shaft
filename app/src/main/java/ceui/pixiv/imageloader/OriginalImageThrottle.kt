package ceui.pixiv.imageloader

import android.os.SystemClock
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 原图加载的全局钳制：视口内有原图正在下载时，对非视口原图主动限速，把带宽让给视口内的图；
 * 视口内的原图完成后解除限速。
 *
 * 切换预计会很频繁，因此状态切换带最小间隔（默认 1.5 秒），间隔内到达的相反诉求会延迟到窗口结束再判定。
 * 限速本身用共享令牌桶（[BYTES_PER_SECOND]）平滑放行，不做急刹或立即提速。
 */
class OriginalImageThrottle(
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val minSwitchIntervalMs: Long = MIN_SWITCH_INTERVAL_MS,
    private val schedule: (delayMs: Long, action: () -> Unit) -> Unit = { delayMs, action ->
        scheduler.schedule(action, delayMs, TimeUnit.MILLISECONDS)
    },
) {
    private class Entry(var viewport: Boolean, var loading: Boolean)

    private val lock = Any()
    private val entries = HashMap<String, Entry>()
    private var throttled = false
    private var lastSwitchAtMs = Long.MIN_VALUE / 2
    private var pendingCheck = false
    private var tokens = BURST_BYTES.toDouble()
    private var lastRefillNs = System.nanoTime()

    val isThrottled: Boolean get() = synchronized(lock) { throttled }

    fun update(id: String, viewport: Boolean, loading: Boolean) {
        synchronized(lock) {
            val entry = entries[id]
            if (entry == null) {
                entries[id] = Entry(viewport, loading)
            } else {
                entry.viewport = viewport
                entry.loading = loading
            }
            reconcileLocked()
        }
    }

    fun remove(id: String) {
        synchronized(lock) {
            if (entries.remove(id) != null) reconcileLocked()
        }
    }

    fun isThrottledFor(owner: String?): Boolean = synchronized(lock) {
        throttled && entries[owner]?.viewport != true
    }

    /** 返回本次允许读取的字节数；未限速时原样放行，限速时受共享令牌桶约束，可能为 0。 */
    fun takeBudget(owner: String?, maxBytes: Int): Int {
        if (maxBytes <= 0) return maxBytes
        synchronized(lock) {
            if (!isThrottledFor(owner)) return maxBytes
            refillLocked(System.nanoTime())
            if (tokens < 1.0) return 0
            val granted = minOf(maxBytes.toLong(), tokens.toLong().coerceAtLeast(1L)).toInt()
            tokens -= granted
            return granted
        }
    }

    /** 限速时距离下一次有预算还需等待的毫秒数；未限速返回 0。 */
    fun nextDelayMs(owner: String?): Long {
        synchronized(lock) {
            if (!isThrottledFor(owner)) return 0L
            refillLocked(System.nanoTime())
            if (tokens >= WAKE_TARGET_BYTES) return 0L
            val missing = WAKE_TARGET_BYTES - tokens
            return ((missing * 1000.0) / BYTES_PER_SECOND).toLong().coerceIn(MIN_WAKE_MS, MAX_WAKE_MS)
        }
    }

    private fun reconcileLocked() {
        var viewportLoading = false
        var backgroundLoading = false
        for (entry in entries.values) {
            if (!entry.loading) continue
            if (entry.viewport) viewportLoading = true else backgroundLoading = true
        }
        val desired = viewportLoading && backgroundLoading
        if (desired == throttled) {
            pendingCheck = false
            return
        }
        val now = clockMs()
        val elapsed = now - lastSwitchAtMs
        if (elapsed >= minSwitchIntervalMs) {
            applyLocked(desired, now)
        } else if (!pendingCheck) {
            pendingCheck = true
            schedule(minSwitchIntervalMs - elapsed) {
                synchronized(lock) {
                    pendingCheck = false
                    reconcileLocked()
                }
            }
        }
    }

    private fun applyLocked(target: Boolean, nowMs: Long) {
        throttled = target
        lastSwitchAtMs = nowMs
        if (target) {
            tokens = BURST_BYTES.toDouble()
            lastRefillNs = System.nanoTime()
        }
    }

    private fun refillLocked(nowNs: Long) {
        val elapsedNs = nowNs - lastRefillNs
        if (elapsedNs <= 0L) return
        lastRefillNs = nowNs
        tokens = minOf(BURST_BYTES.toDouble(), tokens + elapsedNs * BYTES_PER_SECOND / 1_000_000_000.0)
    }

    companion object {
        const val MIN_SWITCH_INTERVAL_MS = 1_500L
        const val BYTES_PER_SECOND = 64L * 1024
        private const val BURST_BYTES = 16 * 1024
        private const val WAKE_TARGET_BYTES = 8 * 1024.0
        private const val MIN_WAKE_MS = 20L
        private const val MAX_WAKE_MS = 500L
        private val scheduler = ScheduledThreadPoolExecutor(1) { runnable ->
            Thread(runnable, "pixiv-image-throttle").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
    }
}
