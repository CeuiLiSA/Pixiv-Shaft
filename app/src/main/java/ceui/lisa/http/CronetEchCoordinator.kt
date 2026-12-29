package ceui.lisa.http

import android.content.Context
import android.os.SystemClock
import ceui.lisa.activities.Shaft
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.chromium.net.CronetEngine
import org.chromium.net.CronetException
import org.chromium.net.UrlRequest
import org.chromium.net.UrlResponseInfo
import timber.log.Timber

/**
 * Cronet 直连 ECH 生命周期协调器：
 * 1. 维护预置/持久化的共享 Cloudflare `ECHConfigList`，并在引擎构建或设置切换时同步到原生 hook 层；
 * 2. 当 QUIC 触发 ECH 拒绝或需要刷新时，通过 single-flight 专用 TCP 路径向当前边缘节点换取
 *    BoringSSL `retry_configs` 并交回持久化；
 * 3. 主 TCP 路径失败或未返回合法新配置时，二级回退到系统 DNS `HTTPS(65)` 查询；
 * 4. 两条路径均不可用（或刷新后 QUIC ECH 仍失败）时，自动回退到普通非 ECH 直连 QUIC 并记录状态供诊断展示。
 */
internal class CronetEchCoordinator(
    private val nativeBridge: NativeBridge,
    private val persistence: CronetEchConfigStore.Persistence,
    private val tcpExchangeRunner: TcpExchangeRunner,
    private val systemDnsFallback: SystemDnsFallback,
    private val tryEchEnabledProvider: () -> Boolean = {
        Shaft.sSettings != null && Shaft.sSettings.isTryEch
    },
    private val directConnectEnabledProvider: () -> Boolean = {
        Shaft.sSettings != null && Shaft.sSettings.isDirectConnect
    },
    private val preflightNativeHooks: () -> Boolean = { true },
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val wallClockMs: () -> Long = { System.currentTimeMillis() },
    private val refreshCooldownMs: Long = DEFAULT_REFRESH_COOLDOWN_MS,
) {

    interface NativeBridge {
        fun ensureHooksInstalled(): Boolean
        fun isAvailable(): Boolean
        fun configure(
            echEnabled: Boolean,
            tcpEchEnabled: Boolean,
            quicEchEnabled: Boolean,
            echConfigList: ByteArray?,
        )

        fun setTcpProbeConfigOverride(echConfigList: ByteArray?) {}
        fun setQuicProbeConfigOverride(echConfigList: ByteArray?) {}
        fun setQuicAllowCfFallback(allow: Boolean) {}
        fun getLastRetryConfigs(): ByteArray?
        fun getQuicRetryConfigs(): ByteArray? = getLastRetryConfigs()
        fun getTcpRetryConfigs(): ByteArray? = getLastRetryConfigs()
        fun getLastSslError(): String? = null
        fun getObservationSnapshot(): CronetEchNative.ObservationSnapshot
    }

    interface TcpExchangeRunner {
        fun runExchange(edgeIp: String, timeoutMs: Long, cancelCheck: () -> Boolean): TcpExchangeOutcome

        fun runQuicExchange(edgeIp: String, timeoutMs: Long, cancelCheck: () -> Boolean): TcpExchangeOutcome =
            runExchange(edgeIp, timeoutMs, cancelCheck)
    }

    interface SystemDnsFallback {
        fun queryEchConfig(timeoutMs: Long, cancelCheck: () -> Boolean): ByteArray?
    }

    data class TcpExchangeOutcome(
        val httpCode: Int?,
        val protocol: String?,
        val error: String? = null,
    )

    data class RefreshResult(
        val canUseEch: Boolean,
        val configUpdated: Boolean,
        val fallbackPlainQuic: Boolean,
        val source: String?,
        val needEngineRotate: Boolean,
        val fallbackGeneration: Long? = null,
    )

    data class StatusSummary(
        val tryEchEnabled: Boolean,
        val nativeHooksAvailable: Boolean,
        val activeForQuic: Boolean,
        val fallbackPlainQuic: Boolean,
        val configSource: String,
        val configBytesLength: Int,
        val tcpAcceptedCount: Long,
        val tcpRejectedCount: Long,
        val quicAcceptedCount: Long,
        val quicRejectedCount: Long,
        val lastAccepted: Boolean,
        val lastIsQuic: Boolean,
    )

    enum class TcpExchangeOutcomeKind {
        RETRY_CONFIGS_CAPTURED,
        ACCEPTED_WITHOUT_RETRY,
        REJECTED_NO_RETRY,
        HOOKS_UNAVAILABLE,
        REQUEST_FAILED,
    }

    data class ConfigSnapshot(
        val configBytes: ByteArray,
        val configBase64: String,
        val configHex: String,
        val source: String,
        val updatedAtMs: Long,
        val tryEchEnabled: Boolean,
        val directConnectEnabled: Boolean,
        val nativeHooksAvailable: Boolean,
        val activeForQuic: Boolean,
        val fallbackPlainQuic: Boolean,
        val tcpAcceptedCount: Long,
        val tcpRejectedCount: Long,
        val quicAcceptedCount: Long,
        val quicRejectedCount: Long,
        val lastAccepted: Boolean,
        val lastIsQuic: Boolean,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ConfigSnapshot) return false
            return configBytes.contentEquals(other.configBytes) &&
                source == other.source &&
                updatedAtMs == other.updatedAtMs &&
                tryEchEnabled == other.tryEchEnabled &&
                directConnectEnabled == other.directConnectEnabled &&
                nativeHooksAvailable == other.nativeHooksAvailable &&
                activeForQuic == other.activeForQuic &&
                fallbackPlainQuic == other.fallbackPlainQuic &&
                tcpAcceptedCount == other.tcpAcceptedCount &&
                tcpRejectedCount == other.tcpRejectedCount &&
                quicAcceptedCount == other.quicAcceptedCount &&
                quicRejectedCount == other.quicRejectedCount &&
                lastAccepted == other.lastAccepted &&
                lastIsQuic == other.lastIsQuic
        }

        override fun hashCode(): Int = configBytes.contentHashCode()
    }

    data class ApplyConfigResult(
        val applied: Boolean,
        val updated: Boolean,
        val needEngineRotate: Boolean,
        val source: String,
        val configBytes: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ApplyConfigResult) return false
            return applied == other.applied &&
                updated == other.updated &&
                needEngineRotate == other.needEngineRotate &&
                source == other.source &&
                configBytes.contentEquals(other.configBytes)
        }

        override fun hashCode(): Int = configBytes.contentHashCode()
    }

    data class TcpExchangeTestResult(
        val outcome: TcpExchangeOutcomeKind,
        val edgeIp: String,
        val forceRetryProbe: Boolean,
        val httpCode: Int?,
        val protocol: String?,
        val elapsedMs: Long,
        val previousBytes: ByteArray,
        val capturedBytes: ByteArray?,
        val updated: Boolean,
        val appliedToRuntime: Boolean,
        val matchesCurrent: Boolean,
        val error: String?,
        val useQuic: Boolean = false,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is TcpExchangeTestResult) return false
            return outcome == other.outcome &&
                edgeIp == other.edgeIp &&
                forceRetryProbe == other.forceRetryProbe &&
                httpCode == other.httpCode &&
                protocol == other.protocol &&
                elapsedMs == other.elapsedMs &&
                previousBytes.contentEquals(other.previousBytes) &&
                (
                    (capturedBytes == null && other.capturedBytes == null) ||
                        (capturedBytes != null && other.capturedBytes != null && capturedBytes.contentEquals(other.capturedBytes))
                    ) &&
                updated == other.updated &&
                appliedToRuntime == other.appliedToRuntime &&
                matchesCurrent == other.matchesCurrent &&
                error == other.error &&
                useQuic == other.useQuic
        }

        override fun hashCode(): Int = previousBytes.contentHashCode()
    }

    private val lock = Any()
    private var currentConfig: ByteArray
    private var currentSource: String
    private var currentUpdatedAtMs: Long
    private var fallbackToPlainQuic = false
    private var fallbackGeneration = 0L
    private var lastRefreshFailedAtMs = Long.MIN_VALUE
    private var lastProactiveProbeFailedAtMs = Long.MIN_VALUE
    private var lastProactiveConfirmedAtMs = Long.MIN_VALUE
    private var lastRefreshedAtMs = Long.MIN_VALUE
    private var lastRefreshVerifiedAtMs = Long.MIN_VALUE

    @Volatile
    private var lastConsumedRetrySeq = 0L

    /** 最近一次刷新完成时的 QUIC ECH 拒绝计数基线，用于区分“刷新前旧握手的残留拒绝”和“刷新后新配置仍被拒”。 */
    private var quicRejectedBaselineAfterRefresh = 0L
    private var inFlightRefresh: CompletableFuture<RefreshResult>? = null

    init {
        val loaded = CronetEchConfigStore.loadOrSeed(persistence)
        currentConfig = loaded.bytes
        currentSource = loaded.source
        currentUpdatedAtMs = loaded.updatedAtMs
        lastConsumedRetrySeq = runCatching { nativeBridge.getObservationSnapshot().retrySeq }.getOrDefault(0L)
    }

    fun isTryEchEnabled(): Boolean = runCatching { tryEchEnabledProvider() }.getOrDefault(false)

    fun isDirectConnectEnabled(): Boolean = runCatching { directConnectEnabledProvider() }.getOrDefault(false)

    fun isQuicEchActive(): Boolean = synchronized(lock) {
        isTryEchEnabled() &&
            nativeBridge.isAvailable() &&
            !fallbackToPlainQuic &&
            currentConfig.isNotEmpty()
    }

    fun snapshotQuicRejectedCount(): Long = nativeBridge.getObservationSnapshot().quicRejectedCount

    fun onEngineBuilt() {
        val enabled = isTryEchEnabled()
        if (enabled) {
            nativeBridge.ensureHooksInstalled()
        }
        syncNativeConfig()
    }

    fun onTryEchSettingChanged() {
        synchronized(lock) {
            fallbackToPlainQuic = false
            lastRefreshFailedAtMs = Long.MIN_VALUE
            lastProactiveProbeFailedAtMs = Long.MIN_VALUE
            lastProactiveConfirmedAtMs = Long.MIN_VALUE
            lastRefreshedAtMs = Long.MIN_VALUE
            lastRefreshVerifiedAtMs = Long.MIN_VALUE
        }
        if (isTryEchEnabled()) {
            nativeBridge.ensureHooksInstalled()
        }
        syncNativeConfig()
    }

    fun onNetworkChanged() {
        synchronized(lock) {
            fallbackToPlainQuic = false
            lastRefreshFailedAtMs = Long.MIN_VALUE
            lastProactiveProbeFailedAtMs = Long.MIN_VALUE
            lastProactiveConfirmedAtMs = Long.MIN_VALUE
            lastRefreshVerifiedAtMs = Long.MIN_VALUE
        }
        syncNativeConfig()
    }

    fun syncNativeConfig() {
        val enabled = isTryEchEnabled() && nativeBridge.isAvailable()
        val cfgCopy: ByteArray
        val quicEnabled: Boolean
        synchronized(lock) {
            cfgCopy = currentConfig.copyOf()
            quicEnabled = enabled && !fallbackToPlainQuic && cfgCopy.isNotEmpty()
        }
        nativeBridge.configure(
            echEnabled = enabled,
            tcpEchEnabled = enabled,
            quicEchEnabled = quicEnabled,
            echConfigList = cfgCopy,
        )
    }

    /**
     * 若刚刚通过 TCP / 系统 DNS 刷新过配置，且刷新之后 QUIC 路径依然观察到新的 ECH 拒绝，
     * 才立即熔断回落到不带 ECH 的普通直连 QUIC，避免同一请求死循环。
     * 刷新前旧引擎/旧配置产生的残留拒绝（并发请求常会看到）不计入，不能因此误关 ECH。
     */
    fun tryFuseAfterRecentRefresh(): Long? = synchronized(lock) {
        val now = clockMs()
        val lastAnchor = maxOf(lastRefreshedAtMs, lastRefreshVerifiedAtMs)
        if (fallbackToPlainQuic || lastAnchor == Long.MIN_VALUE ||
            now - lastAnchor >= RECENT_REFRESH_WINDOW_MS
        ) {
            return null
        }
        val rejected = runCatching { nativeBridge.getObservationSnapshot().quicRejectedCount }.getOrDefault(0L)
        if (rejected <= quicRejectedBaselineAfterRefresh) return null
        val generation = enterPlainQuicFallbackLocked()
        syncNativeConfig()
        generation
    }

    fun isInPlainQuicFallback(): Boolean = synchronized(lock) { fallbackToPlainQuic }

    fun currentFallbackGeneration(): Long? = synchronized(lock) {
        if (fallbackToPlainQuic && fallbackGeneration > 0L) fallbackGeneration else null
    }

    /** 最近一次 ECH 配置刷新是否仍在短窗口内（仅配置字节实际变更时置位）。 */
    fun wasRecentlyRefreshed(): Boolean = synchronized(lock) {
        lastRefreshedAtMs != Long.MIN_VALUE &&
            clockMs() - lastRefreshedAtMs < RECENT_REFRESH_WINDOW_MS
    }

    /** 最近一次 ECH 配置更新或未变刷新验证是否仍在短窗口内，用于合并并发残留拒绝。 */
    fun hasRecentRefreshWindow(): Boolean = synchronized(lock) {
        val lastAnchor = maxOf(lastRefreshedAtMs, lastRefreshVerifiedAtMs)
        lastAnchor != Long.MIN_VALUE && clockMs() - lastAnchor < RECENT_REFRESH_WINDOW_MS
    }

    fun fallbackToPlainQuic() {
        synchronized(lock) {
            enterPlainQuicFallbackLocked()
        }
        syncNativeConfig()
    }

    private fun enterPlainQuicFallbackLocked(): Long? {
        if (fallbackToPlainQuic) return null
        fallbackToPlainQuic = true
        return ++fallbackGeneration
    }

    fun getStatusSummary(): StatusSummary {
        val snap = nativeBridge.getObservationSnapshot()
        val enabled = isTryEchEnabled()
        val available = nativeBridge.isAvailable()
        return synchronized(lock) {
            StatusSummary(
                tryEchEnabled = enabled,
                nativeHooksAvailable = available,
                activeForQuic = enabled && available && !fallbackToPlainQuic && currentConfig.isNotEmpty(),
                fallbackPlainQuic = fallbackToPlainQuic,
                configSource = currentSource,
                configBytesLength = currentConfig.size,
                tcpAcceptedCount = snap.tcpAcceptedCount,
                tcpRejectedCount = snap.tcpRejectedCount,
                quicAcceptedCount = snap.quicAcceptedCount,
                quicRejectedCount = snap.quicRejectedCount,
                lastAccepted = snap.lastAccepted,
                lastIsQuic = snap.lastIsQuic,
            )
        }
    }

    fun getConfigSnapshot(): ConfigSnapshot {
        val snap = nativeBridge.getObservationSnapshot()
        val tryEch = isTryEchEnabled()
        val direct = isDirectConnectEnabled()
        val available = nativeBridge.isAvailable()
        return synchronized(lock) {
            val bytesCopy = currentConfig.copyOf()
            ConfigSnapshot(
                configBytes = bytesCopy,
                configBase64 = CronetEchConfigStore.encodeBase64(bytesCopy),
                configHex = CronetEchConfigStore.encodeHex(bytesCopy),
                source = currentSource,
                updatedAtMs = currentUpdatedAtMs,
                tryEchEnabled = tryEch,
                directConnectEnabled = direct,
                nativeHooksAvailable = available,
                activeForQuic = tryEch && available && !fallbackToPlainQuic && bytesCopy.isNotEmpty(),
                fallbackPlainQuic = fallbackToPlainQuic,
                tcpAcceptedCount = snap.tcpAcceptedCount,
                tcpRejectedCount = snap.tcpRejectedCount,
                quicAcceptedCount = snap.quicAcceptedCount,
                quicRejectedCount = snap.quicRejectedCount,
                lastAccepted = snap.lastAccepted,
                lastIsQuic = snap.lastIsQuic,
            )
        }
    }

    fun applyManualConfig(
        bytes: ByteArray,
        source: String = CronetEchConfigStore.SOURCE_MANUAL_IMPORT,
    ): ApplyConfigResult {
        if (!DnsWireCodec.isValidEchConfigList(bytes)) {
            val fallbackBytes = synchronized(lock) { currentConfig.copyOf() }
            val fallbackSource = synchronized(lock) { currentSource }
            return ApplyConfigResult(
                applied = false,
                updated = false,
                needEngineRotate = false,
                source = fallbackSource,
                configBytes = fallbackBytes,
            )
        }
        val updated = acceptNewConfig(bytes, source)
        val resultSource = if (updated) source else synchronized(lock) { currentSource }
        val resultBytes = if (updated) bytes.copyOf() else synchronized(lock) { currentConfig.copyOf() }
        return ApplyConfigResult(
            applied = true,
            updated = updated,
            needEngineRotate = updated && isTryEchEnabled() && isDirectConnectEnabled(),
            source = resultSource,
            configBytes = resultBytes,
        )
    }

    fun resetToSeedConfig(): ApplyConfigResult {
        runCatching { persistence.clear() }
        val seed = CronetEchConfigStore.seedBytes()
        val updated = synchronized(lock) {
            val changed = !currentConfig.contentEquals(seed) || currentSource != CronetEchConfigStore.SOURCE_SEED
            currentConfig = seed
            currentSource = CronetEchConfigStore.SOURCE_SEED
            currentUpdatedAtMs = 0L
            fallbackToPlainQuic = false
            lastRefreshFailedAtMs = Long.MIN_VALUE
            lastProactiveProbeFailedAtMs = Long.MIN_VALUE
            lastProactiveConfirmedAtMs = Long.MIN_VALUE
            lastRefreshedAtMs = Long.MIN_VALUE
            lastRefreshVerifiedAtMs = Long.MIN_VALUE
            changed
        }
        syncNativeConfig()
        return ApplyConfigResult(
            applied = true,
            updated = updated,
            needEngineRotate = isTryEchEnabled() && isDirectConnectEnabled(),
            source = CronetEchConfigStore.SOURCE_SEED,
            configBytes = seed.copyOf(),
        )
    }

    /**
     * 试验性诊断测试：在专用 TCP 路径上向 `edgeIp` 发起握手，验证 ECH 配置换取/接受链路。
     * - `forceRetryProbe = false`：携带当前配置；若边缘拒绝并返回 `retry_configs`，按 `applyRetryResult` 更新并持久化。
     * - `forceRetryProbe = true`：仅在 TCP 覆盖槽临时注入 `config_id` 错配的合法探测配置，不干扰并发 QUIC，
     *   用于即使当前配置仍然有效时也可实测边缘返回 `retry_configs`。
     */
    fun testTcpExchange(
        edgeIp: String,
        forceRetryProbe: Boolean = false,
        applyRetryResult: Boolean = !forceRetryProbe,
        cancelCheck: () -> Boolean = { false },
    ): TcpExchangeTestResult = runProbeExchange(
        useQuic = false,
        edgeIp = edgeIp,
        forceRetryProbe = forceRetryProbe,
        applyRetryResult = applyRetryResult,
        cancelCheck = cancelCheck,
    )

    fun testQuicExchange(
        edgeIp: String,
        forceRetryProbe: Boolean = false,
        applyRetryResult: Boolean = !forceRetryProbe,
        cancelCheck: () -> Boolean = { false },
    ): TcpExchangeTestResult = runProbeExchange(
        useQuic = true,
        edgeIp = edgeIp,
        forceRetryProbe = forceRetryProbe,
        applyRetryResult = applyRetryResult,
        cancelCheck = cancelCheck,
    )

    private fun runProbeExchange(
        useQuic: Boolean,
        edgeIp: String,
        forceRetryProbe: Boolean,
        applyRetryResult: Boolean,
        cancelCheck: () -> Boolean,
    ): TcpExchangeTestResult {
        val initialBytes: ByteArray
        val initialSource: String
        synchronized(lock) {
            if (currentConfig.isEmpty()) {
                val loaded = CronetEchConfigStore.loadOrSeed(persistence)
                currentConfig = loaded.bytes
                currentSource = loaded.source
                currentUpdatedAtMs = loaded.updatedAtMs
            }
            initialBytes = currentConfig.copyOf()
            initialSource = currentSource
        }
        val startNs = System.nanoTime()
        val elapsedNow = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs).coerceAtLeast(0L) }
        if (!nativeBridge.ensureHooksInstalled()) {
            runCatching { preflightNativeHooks() }
        }
        if (!nativeBridge.ensureHooksInstalled()) {
            return TcpExchangeTestResult(
                outcome = TcpExchangeOutcomeKind.HOOKS_UNAVAILABLE,
                edgeIp = edgeIp,
                forceRetryProbe = forceRetryProbe,
                httpCode = null,
                protocol = null,
                elapsedMs = elapsedNow(),
                previousBytes = initialBytes,
                capturedBytes = null,
                updated = false,
                appliedToRuntime = false,
                matchesCurrent = false,
                error = "native ECH hooks unavailable",
                useQuic = useQuic,
            )
        }

        val keepQuicEnabled = synchronized(lock) {
            isTryEchEnabled() && nativeBridge.isAvailable() && !fallbackToPlainQuic && initialBytes.isNotEmpty()
        }
        val beforeSnap = nativeBridge.getObservationSnapshot()
        val outcome = try {
            nativeBridge.configure(
                echEnabled = true,
                tcpEchEnabled = !useQuic,
                quicEchEnabled = useQuic || keepQuicEnabled,
                echConfigList = initialBytes,
            )
            if (forceRetryProbe) {
                val probeBytes = CronetEchConfigStore.buildProbeMismatchedConfig(initialBytes)
                if (useQuic) {
                    nativeBridge.setQuicProbeConfigOverride(probeBytes)
                } else {
                    nativeBridge.setTcpProbeConfigOverride(probeBytes)
                }
            }
            runCatching {
                if (useQuic) {
                    tcpExchangeRunner.runQuicExchange(edgeIp, TCP_EXCHANGE_TIMEOUT_MS, cancelCheck)
                } else {
                    tcpExchangeRunner.runExchange(edgeIp, TCP_EXCHANGE_TIMEOUT_MS, cancelCheck)
                }
            }.getOrElse { err ->
                TcpExchangeOutcome(null, null, err.message ?: err.javaClass.simpleName)
            }
        } finally {
            nativeBridge.setTcpProbeConfigOverride(null)
            nativeBridge.setQuicProbeConfigOverride(null)
            syncNativeConfig()
        }
        val elapsedMs = elapsedNow()
        val afterSnap = nativeBridge.getObservationSnapshot()

        val transportFilter = if (useQuic) RetryTransportFilter.QUIC_ONLY else RetryTransportFilter.TCP_ONLY
        val captured = synchronized(lock) {
            selectUnconsumedRetryConfigLocked(afterSnap, beforeSnap, transportFilter)
        }
        if (captured != null) {
            val retryBytes = captured.bytes
            val matchesCurrent = retryBytes.contentEquals(initialBytes)
            var changed = false
            var applied = false
            if (applyRetryResult) {
                val retrySource = if (useQuic) {
                    CronetEchConfigStore.SOURCE_QUIC_RETRY
                } else {
                    captured.source
                }
                changed = acceptNewConfig(retryBytes, retrySource)
                applied = changed
            }
            return TcpExchangeTestResult(
                outcome = TcpExchangeOutcomeKind.RETRY_CONFIGS_CAPTURED,
                edgeIp = edgeIp,
                forceRetryProbe = forceRetryProbe,
                httpCode = outcome.httpCode,
                protocol = outcome.protocol,
                elapsedMs = elapsedMs,
                previousBytes = initialBytes,
                capturedBytes = retryBytes,
                updated = changed,
                appliedToRuntime = applied,
                matchesCurrent = matchesCurrent,
                error = outcome.error,
                useQuic = useQuic,
            )
        }

        val acceptedDelta = if (useQuic) {
            afterSnap.quicAcceptedCount - beforeSnap.quicAcceptedCount
        } else {
            afterSnap.tcpAcceptedCount - beforeSnap.tcpAcceptedCount
        }
        if (acceptedDelta > 0L) {
            if (!useQuic && !forceRetryProbe && initialSource == CronetEchConfigStore.SOURCE_SEED) {
                acceptNewConfig(
                    initialBytes,
                    CronetEchConfigStore.SOURCE_TCP_CONFIRMED,
                    allowSameBytes = true,
                )
            }
            return TcpExchangeTestResult(
                outcome = TcpExchangeOutcomeKind.ACCEPTED_WITHOUT_RETRY,
                edgeIp = edgeIp,
                forceRetryProbe = forceRetryProbe,
                httpCode = outcome.httpCode,
                protocol = outcome.protocol,
                elapsedMs = elapsedMs,
                previousBytes = initialBytes,
                capturedBytes = null,
                updated = false,
                appliedToRuntime = false,
                matchesCurrent = true,
                error = null,
                useQuic = useQuic,
            )
        }

        val rejectedDelta = if (useQuic) {
            afterSnap.quicRejectedCount - beforeSnap.quicRejectedCount
        } else {
            afterSnap.tcpRejectedCount - beforeSnap.tcpRejectedCount
        }
        if (rejectedDelta > 0L) {
            return TcpExchangeTestResult(
                outcome = TcpExchangeOutcomeKind.REJECTED_NO_RETRY,
                edgeIp = edgeIp,
                forceRetryProbe = forceRetryProbe,
                httpCode = outcome.httpCode,
                protocol = outcome.protocol,
                elapsedMs = elapsedMs,
                previousBytes = initialBytes,
                capturedBytes = null,
                updated = false,
                appliedToRuntime = false,
                matchesCurrent = false,
                error = buildString {
                    append(
                        outcome.error ?: if (useQuic) {
                            "QUIC ECH rejected without retry_configs"
                        } else {
                            "TCP ECH rejected without retry_configs"
                        },
                    )
                    val sslErr = nativeBridge.getLastSslError()?.takeIf { it.isNotBlank() }
                    val cfDetail = CronetEchNative.lastCfVerifyDetail
                    val retryDelta = afterSnap.retrySeq - beforeSnap.retrySeq
                    val retryLen = nativeBridge.getLastRetryConfigs()?.size ?: -1
                    if (sslErr != null) {
                        append(" (")
                        append(sslErr)
                        if (cfDetail != null && sslErr.contains("cfVerify=")) {
                            append(", ")
                            append(cfDetail)
                        }
                        append(", rSeq=")
                        append(retryDelta)
                        append(", rLen=")
                        append(retryLen)
                        append(')')
                    }
                },
                useQuic = useQuic,
            )
        }

        val diagDetail = if (outcome.error != null) {
            val cfDetail = CronetEchNative.lastCfVerifyDetail
            if (cfDetail != null && outcome.error.contains("cfVerify=")) {
                "${outcome.error} [$cfDetail]"
            } else {
                outcome.error
            }
        } else {
            val baseMsg = if (useQuic) "QUIC exchange failed" else "TCP exchange failed"
            val obsDelta = afterSnap.obsSeq - beforeSnap.obsSeq
            val runDelta = afterSnap.runHits - beforeSnap.runHits
            val runEchDelta = afterSnap.runEchHits - beforeSnap.runEchHits
            val hsHex = java.lang.Long.toHexString(afterSnap.lastHsFlags)
            val diag = afterSnap.lastHsDiag
            val cfgLen = diag and 0xffffL
            val maxVer = java.lang.Long.toHexString((diag ushr 16) and 0xffffL)
            val echOuter = (diag ushr 32) and 0x1L
            val cfVerify = (diag ushr 40) and 0xffL
            val grease = (diag ushr 48) and 0x1L
            val earlyOuter = (diag ushr 49) and 0x1L
            "$baseMsg [obsDelta=$obsDelta, run=$runDelta/$runEchDelta, hs=0x$hsHex, cfg=$cfgLen, ver=0x$maxVer, outer=$echOuter/$earlyOuter, cf=$cfVerify, gr=$grease, lastQuic=${afterSnap.lastIsQuic}, " +
                "lastAcc=${afterSnap.lastAccepted}, lastRej=${afterSnap.lastRejected}, " +
                "qAcc=${afterSnap.quicAcceptedCount}, qRej=${afterSnap.quicRejectedCount}, " +
                "tAcc=${afterSnap.tcpAcceptedCount}]"
        }
        return TcpExchangeTestResult(
            outcome = TcpExchangeOutcomeKind.REQUEST_FAILED,
            edgeIp = edgeIp,
            forceRetryProbe = forceRetryProbe,
            httpCode = outcome.httpCode,
            protocol = outcome.protocol,
            elapsedMs = elapsedMs,
            previousBytes = initialBytes,
            capturedBytes = null,
            updated = false,
            appliedToRuntime = false,
            matchesCurrent = false,
            error = diagDetail,
            useQuic = useQuic,
        )
    }

    /**
     * 单飞刷新 ECH 配置：
     * 1. 主路径：专用 TCP 路径带着当前/预置 ECHConfig 直连 `edgeIp` 握手，从 BoringSSL 读取 `retry_configs` 或确认有效；
     * 2. 二级回退：主路径失败或未拿到合法新配置时，走系统 DNS 查询 `HTTPS(65)` 记录；
     * 3. 均失败时标记回落到普通非 ECH QUIC。
     */
    fun refreshEchConfig(
        edgeIp: String,
        force: Boolean,
        cancelCheck: () -> Boolean = { false },
        allowFuseFallback: Boolean = true,
    ): RefreshResult {
        if (!isTryEchEnabled()) {
            return RefreshResult(
                canUseEch = false,
                configUpdated = false,
                fallbackPlainQuic = false,
                source = null,
                needEngineRotate = false,
            )
        }
        if (!nativeBridge.ensureHooksInstalled()) {
            return RefreshResult(
                canUseEch = false,
                configUpdated = false,
                fallbackPlainQuic = allowFuseFallback,
                source = null,
                needEngineRotate = false,
            )
        }

        val future: CompletableFuture<RefreshResult>
        val isLeader: Boolean
        synchronized(lock) {
            val existing = inFlightRefresh
            if (existing != null) {
                future = existing
                isLeader = false
            } else {
                val now = clockMs()
                if (!force && !allowFuseFallback) {
                    val failedCooling = lastProactiveProbeFailedAtMs != Long.MIN_VALUE &&
                        now - lastProactiveProbeFailedAtMs < refreshCooldownMs
                    val confirmedCooling = lastProactiveConfirmedAtMs != Long.MIN_VALUE &&
                        now - lastProactiveConfirmedAtMs < refreshCooldownMs
                    if (failedCooling || confirmedCooling) {
                        return RefreshResult(
                            canUseEch = false,
                            configUpdated = false,
                            fallbackPlainQuic = false,
                            source = currentSource,
                            needEngineRotate = false,
                        )
                    }
                }
                if (!force && allowFuseFallback &&
                    lastRefreshFailedAtMs != Long.MIN_VALUE &&
                    now - lastRefreshFailedAtMs < refreshCooldownMs
                ) {
                    return RefreshResult(
                        canUseEch = !fallbackToPlainQuic,
                        configUpdated = false,
                        fallbackPlainQuic = fallbackToPlainQuic,
                        source = currentSource,
                        needEngineRotate = false,
                    )
                }
                val created = CompletableFuture<RefreshResult>()
                inFlightRefresh = created
                future = created
                isLeader = true
            }
        }

        if (!isLeader) {
            return awaitRefreshFuture(future, cancelCheck)
        }

        val result = try {
            executeRefreshAsLeader(edgeIp, cancelCheck, allowFuseFallback)
        } catch (t: Throwable) {
            Timber.tag(TAG).w(t, "Unexpected ECH refresh failure")
            if (allowFuseFallback) {
                finishRefreshInPlainQuicFallback()
            } else {
                RefreshResult(
                    canUseEch = false,
                    configUpdated = false,
                    fallbackPlainQuic = isInPlainQuicFallback(),
                    source = null,
                    needEngineRotate = false,
                )
            }
        } finally {
            synchronized(lock) {
                if (inFlightRefresh === future) {
                    inFlightRefresh = null
                }
            }
        }
        future.complete(result)
        return result
    }

    /** 待消费 retry_configs 的采纳结果。 */
    enum class PendingRetryAdoption {
        NONE,
        SAME_AS_CURRENT,
        UPDATED,
    }

    // Cronet may return a successful TCP response after its QUIC handshake was rejected.
    fun applyPendingRetryConfig(): Boolean =
        adoptPendingRetryConfig() == PendingRetryAdoption.UPDATED

    /**
     * 尝试消费原生层已捕获的合法 retry_configs 并热同步到原生配置：
     * - [PendingRetryAdoption.UPDATED]：拿到了与当前配置不同的新配置，已持久化并同步；
     * - [PendingRetryAdoption.SAME_AS_CURRENT]：服务端返回的配置与当前一致，说明拒绝来自旧配置/
     *   旧引擎的残留握手，无需更新配置，但调用方仍应重建引擎清理旧连接后重试；
     * - [PendingRetryAdoption.NONE]：没有新的合法捕获（或刷新正由其他线程进行）。
     */
    fun adoptPendingRetryConfig(): PendingRetryAdoption = synchronized(lock) {
        if (!isTryEchEnabled() || inFlightRefresh != null) {
            return PendingRetryAdoption.NONE
        }
        consumePendingRetryConfigLocked()
    }

    private enum class RetryTransportFilter {
        ANY,
        QUIC_ONLY,
        TCP_ONLY,
    }

    private data class CapturedRetryConfig(val bytes: ByteArray, val source: String)

    /**
     * 取出尚未消费的合法 retry_configs：
     * - 新原生层按 QUIC / TCP 分槽上报，QUIC 有未消费的合法配置时优先采用（QUIC 占优），
     *   否则回退到 TCP 槽；诊断探测可按通道过滤，避免跨通道误采后台槽位；
     * - 旧快照（无分槽序号）走单槽兼容路径。
     * 无论选中还是跳过，都会推进 [lastConsumedRetrySeq]，避免同一轮握手被重复消费。
     */
    private fun selectUnconsumedRetryConfigLocked(
        snapshot: CronetEchNative.ObservationSnapshot,
        baseline: CronetEchNative.ObservationSnapshot? = null,
        transportFilter: RetryTransportFilter = RetryTransportFilter.ANY,
    ): CapturedRetryConfig? {
        val quicSeq = snapshot.quicRetrySeq
        val tcpSeq = snapshot.tcpRetrySeq
        if (quicSeq > 0L || tcpSeq > 0L) {
            val quicFloor = maxOf(lastConsumedRetrySeq, baseline?.quicRetrySeq ?: 0L)
            val tcpFloor = maxOf(lastConsumedRetrySeq, baseline?.tcpRetrySeq ?: 0L)
            val quicEligible = transportFilter != RetryTransportFilter.TCP_ONLY && quicSeq > quicFloor
            val tcpEligible = transportFilter != RetryTransportFilter.QUIC_ONLY && tcpSeq > tcpFloor
            if (!quicEligible && !tcpEligible) return null
            lastConsumedRetrySeq = when (transportFilter) {
                RetryTransportFilter.ANY -> maxOf(lastConsumedRetrySeq, quicSeq, tcpSeq)
                RetryTransportFilter.QUIC_ONLY -> maxOf(lastConsumedRetrySeq, quicSeq)
                RetryTransportFilter.TCP_ONLY -> maxOf(lastConsumedRetrySeq, tcpSeq)
            }
            if (quicEligible) {
                val quicBytes = nativeBridge.getQuicRetryConfigs()
                if (quicBytes != null && DnsWireCodec.isValidEchConfigList(quicBytes)) {
                    return CapturedRetryConfig(quicBytes, CronetEchConfigStore.SOURCE_QUIC_RETRY)
                }
            }
            if (tcpEligible) {
                val tcpBytes = nativeBridge.getTcpRetryConfigs()
                if (tcpBytes != null && DnsWireCodec.isValidEchConfigList(tcpBytes)) {
                    return CapturedRetryConfig(tcpBytes, CronetEchConfigStore.SOURCE_TCP_RETRY)
                }
            }
            return null
        }
        if (transportFilter == RetryTransportFilter.QUIC_ONLY && !snapshot.lastRetryIsQuic) return null
        if (transportFilter == RetryTransportFilter.TCP_ONLY && snapshot.lastRetryIsQuic) return null
        if (snapshot.retrySeq <= maxOf(lastConsumedRetrySeq, baseline?.retrySeq ?: 0L)) return null
        lastConsumedRetrySeq = maxOf(lastConsumedRetrySeq, snapshot.retrySeq)
        val bytes = nativeBridge.getLastRetryConfigs() ?: return null
        if (!DnsWireCodec.isValidEchConfigList(bytes)) return null
        val source = if (snapshot.lastRetryIsQuic) {
            CronetEchConfigStore.SOURCE_QUIC_RETRY
        } else {
            CronetEchConfigStore.SOURCE_TCP_RETRY
        }
        return CapturedRetryConfig(bytes, source)
    }

    private fun consumePendingRetryConfigLocked(): PendingRetryAdoption {
        val snapshot = nativeBridge.getObservationSnapshot()
        val captured = selectUnconsumedRetryConfigLocked(snapshot) ?: return PendingRetryAdoption.NONE
        if (captured.bytes.contentEquals(currentConfig)) return PendingRetryAdoption.SAME_AS_CURRENT
        acceptNewConfig(captured.bytes, captured.source)
        Timber.tag(TAG).i(
            "ECH config refreshed directly from %s retry_configs (%d bytes)",
            captured.source,
            captured.bytes.size,
        )
        return PendingRetryAdoption.UPDATED
    }

    private fun executeRefreshAsLeader(
        edgeIp: String,
        cancelCheck: () -> Boolean,
        allowFuseFallback: Boolean,
    ): RefreshResult {
        // 确保专用 TCP 路径发包前已注入当前配置（或种子）。
        val initialBytes: ByteArray
        val initialSource: String
        synchronized(lock) {
            if (currentConfig.isEmpty()) {
                val loaded = CronetEchConfigStore.loadOrSeed(persistence)
                currentConfig = loaded.bytes
                currentSource = loaded.source
            }
            initialBytes = currentConfig.copyOf()
            initialSource = currentSource
        }
        // 若上一轮 QUIC ECH 失败本身已经让 BoringSSL 吐出了新的 retry_configs，直接复用并轮换引擎，
        // 避免在 TCP 443 被中间人 RST 的网络下多发一次无谓的 TCP 探测。
        val pending = synchronized(lock) { consumePendingRetryConfigLocked() }
        if (pending != PendingRetryAdoption.NONE) {
            val changed = pending == PendingRetryAdoption.UPDATED
            if (!changed) markRefreshVerifiedWithoutConfigChange()
            return configRefreshResult(changed, rotateUnchanged = true)
        }

        nativeBridge.configure(
            echEnabled = true,
            tcpEchEnabled = true,
            quicEchEnabled = true,
            echConfigList = initialBytes,
        )

        val beforeSnap = nativeBridge.getObservationSnapshot()
        val winnerResult = runConcurrentExchangeRace(
            edgeIp = edgeIp,
            initialBytes = initialBytes,
            initialSource = initialSource,
            beforeSnap = beforeSnap,
            cancelCheck = cancelCheck,
            requireQuicOrRetry = !allowFuseFallback,
        )
        if (winnerResult != null) {
            return winnerResult
        }

        if (!allowFuseFallback) {
            // 主动恢复路径：拿不到新配置时保持现状（继续启用 ECH、不写熔断冷却、不降级普通 QUIC），
            // 仅记录独立的主动探测冷却避免死节点反复阻塞 4 秒，让上层继续按普通传输失败走边缘容灾。
            synchronized(lock) {
                lastProactiveProbeFailedAtMs = clockMs()
            }
            Timber.tag(TAG).i(
                "Proactive ECH recovery yielded no usable config; keeping current ECH state",
            )
            return RefreshResult(
                canUseEch = false,
                configUpdated = false,
                fallbackPlainQuic = false,
                source = synchronized(lock) { currentSource },
                needEngineRotate = false,
            )
        }

        Timber.tag(TAG).w(
            "Concurrent QUIC/TCP ECH exchange yielded no valid config; falling back to system DNS HTTPS(65)",
        )

        if (!cancelCheck()) {
            val dnsBytes = runCatching {
                systemDnsFallback.queryEchConfig(SYSTEM_DNS_TIMEOUT_MS, cancelCheck)
            }.getOrNull()
            if (dnsBytes != null && DnsWireCodec.isValidEchConfigList(dnsBytes)) {
                val changed = acceptNewConfig(dnsBytes, CronetEchConfigStore.SOURCE_SYSTEM_DNS)
                if (!changed) markRefreshVerifiedWithoutConfigChange()
                Timber.tag(TAG).i(
                    "ECH config obtained via system DNS HTTPS(65) fallback (%d bytes, changed=%s)",
                    dnsBytes.size,
                    changed,
                )
                return configRefreshResult(changed)
            }
        }

        Timber.tag(TAG).w("All ECH refresh paths failed; falling back to plain QUIC direct connect")
        return finishRefreshInPlainQuicFallback()
    }

    private fun configRefreshResult(changed: Boolean, rotateUnchanged: Boolean = false): RefreshResult = synchronized(lock) {
        RefreshResult(
            canUseEch = !fallbackToPlainQuic,
            configUpdated = changed,
            fallbackPlainQuic = fallbackToPlainQuic,
            source = currentSource,
            needEngineRotate = changed || (rotateUnchanged && !fallbackToPlainQuic),
        )
    }

    private fun finishRefreshInPlainQuicFallback(): RefreshResult {
        val generation = synchronized(lock) {
            lastRefreshFailedAtMs = clockMs()
            enterPlainQuicFallbackLocked()
        }
        syncNativeConfig()
        return RefreshResult(
            canUseEch = false,
            configUpdated = false,
            fallbackPlainQuic = true,
            source = null,
            needEngineRotate = generation != null,
            fallbackGeneration = generation,
        )
    }

    private fun runConcurrentExchangeRace(
        edgeIp: String,
        initialBytes: ByteArray,
        initialSource: String,
        beforeSnap: CronetEchNative.ObservationSnapshot,
        cancelCheck: () -> Boolean,
        requireQuicOrRetry: Boolean = false,
    ): RefreshResult? {
        val winnerFound = java.util.concurrent.atomic.AtomicBoolean(false)
        val winnerRef = AtomicReference<RefreshResult?>(null)
        val doneLatch = CountDownLatch(1)
        val remaining = AtomicInteger(2)
        val raceLock = Any()

        fun runBranch(isQuic: Boolean) {
            try {
                val branchCancel = { cancelCheck() || winnerFound.get() }
                val outcome = runCatching {
                    if (isQuic) {
                        tcpExchangeRunner.runQuicExchange(edgeIp, TCP_EXCHANGE_TIMEOUT_MS, branchCancel)
                    } else {
                        tcpExchangeRunner.runExchange(edgeIp, TCP_EXCHANGE_TIMEOUT_MS, branchCancel)
                    }
                }.getOrElse { err ->
                    TcpExchangeOutcome(null, null, err.message ?: err.javaClass.simpleName)
                }

                synchronized(raceLock) {
                    if (!winnerFound.get()) {
                        val afterSnap = nativeBridge.getObservationSnapshot()
                        val captured = synchronized(lock) {
                            selectUnconsumedRetryConfigLocked(afterSnap, beforeSnap)
                        }
                        if (captured != null) {
                            val retryBytes = captured.bytes
                            val retrySource = captured.source
                            val changed = acceptNewConfig(retryBytes, retrySource)
                            if (!changed) markRefreshVerifiedWithoutConfigChange()
                            winnerFound.set(true)
                            winnerRef.set(configRefreshResult(changed))
                            Timber.tag(TAG).i(
                                "ECH config refreshed via concurrent %s retry_configs (%d bytes, changed=%s)",
                                retrySource,
                                retryBytes.size,
                                changed,
                            )
                            doneLatch.countDown()
                            return
                        }

                        val accepted = if (isQuic) {
                            afterSnap.quicAcceptedCount > beforeSnap.quicAcceptedCount
                        } else {
                            afterSnap.tcpAcceptedCount > beforeSnap.tcpAcceptedCount
                        }
                        // 主动恢复 h3 路径下，仅 TCP 接受旧配置（无 retry_configs）不能证明该边缘 IP 的
                        // QUIC 可用；若直接判为恢复成功会跳过边缘容灾并锁死在 UDP 被阻断的节点上。
                        if (accepted && (!requireQuicOrRetry || isQuic)) {
                            if (initialSource == CronetEchConfigStore.SOURCE_SEED) {
                                acceptNewConfig(
                                    initialBytes,
                                    CronetEchConfigStore.SOURCE_TCP_CONFIRMED,
                                    allowSameBytes = true,
                                )
                            } else {
                                synchronized(lock) {
                                    fallbackToPlainQuic = false
                                    lastProactiveProbeFailedAtMs = Long.MIN_VALUE
                                    lastProactiveConfirmedAtMs = clockMs()
                                    lastRefreshVerifiedAtMs = clockMs()
                                    quicRejectedBaselineAfterRefresh = runCatching {
                                        nativeBridge.getObservationSnapshot().quicRejectedCount
                                    }.getOrDefault(0L)
                                }
                                syncNativeConfig()
                                synchronized(lock) {
                                    val postSyncRejected = runCatching {
                                        nativeBridge.getObservationSnapshot().quicRejectedCount
                                    }.getOrDefault(0L)
                                    if (postSyncRejected > quicRejectedBaselineAfterRefresh) {
                                        quicRejectedBaselineAfterRefresh = postSyncRejected
                                    }
                                }
                            }
                            winnerFound.set(true)
                            winnerRef.set(
                                RefreshResult(
                                    canUseEch = true,
                                    configUpdated = false,
                                    fallbackPlainQuic = false,
                                    source = CronetEchConfigStore.SOURCE_TCP_CONFIRMED,
                                    needEngineRotate = true,
                                ),
                            )
                            Timber.tag(TAG).i(
                                "Current ECH config confirmed accepted on concurrent %s path (http=%s, proto=%s)",
                                if (isQuic) "QUIC" else "TCP",
                                outcome.httpCode,
                                outcome.protocol,
                            )
                            doneLatch.countDown()
                            return
                        }
                    }
                }
            } finally {
                if (remaining.decrementAndGet() == 0) {
                    doneLatch.countDown()
                }
            }
        }

        nativeBridge.setQuicAllowCfFallback(true)
        try {
            refreshRaceExecutor.execute { runBranch(isQuic = true) }
            refreshRaceExecutor.execute { runBranch(isQuic = false) }
            val startNs = System.nanoTime()
            val maxWaitMs = TCP_EXCHANGE_TIMEOUT_MS + 500L
            while (doneLatch.count > 0L) {
                if (cancelCheck()) {
                    break
                }
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
                val rem = maxWaitMs - elapsedMs
                if (rem <= 0L) {
                    break
                }
                try {
                    doneLatch.await(minOf(50L, rem), TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        } finally {
            winnerFound.set(true)
            nativeBridge.setQuicAllowCfFallback(false)
            syncNativeConfig()
        }
        return winnerRef.get()
    }

    private fun acceptNewConfig(
        bytes: ByteArray,
        source: String,
        allowSameBytes: Boolean = false,
    ): Boolean {
        synchronized(lock) {
            if (!allowSameBytes && currentConfig.contentEquals(bytes)) {
                return false
            }
        }
        val nowWall = wallClockMs()
        val updated = synchronized(lock) {
            if (!allowSameBytes && currentConfig.contentEquals(bytes)) {
                return@synchronized false
            }
            currentConfig = bytes.copyOf()
            currentSource = source
            currentUpdatedAtMs = nowWall
            fallbackToPlainQuic = false
            lastRefreshFailedAtMs = Long.MIN_VALUE
            lastProactiveProbeFailedAtMs = Long.MIN_VALUE
            lastProactiveConfirmedAtMs = Long.MIN_VALUE
            lastRefreshedAtMs = clockMs()
            lastRefreshVerifiedAtMs = Long.MIN_VALUE
            quicRejectedBaselineAfterRefresh = runCatching {
                nativeBridge.getObservationSnapshot().quicRejectedCount
            }.getOrDefault(0L)
            true
        }
        if (!updated) return false
        runCatching { persistence.save(bytes, source, nowWall) }
        syncNativeConfig()
        synchronized(lock) {
            val postSyncRejected = runCatching {
                nativeBridge.getObservationSnapshot().quicRejectedCount
            }.getOrDefault(0L)
            if (postSyncRejected > quicRejectedBaselineAfterRefresh) {
                quicRejectedBaselineAfterRefresh = postSyncRejected
            }
        }
        return true
    }

    /**
     * 显式刷新确认当前配置字节已是最新的（无需重写持久化，也不影响 [wasRecentlyRefreshed]），
     * 但仍记录验证时间锚点与当前 QUIC 拒绝计数基线，确保后续若 QUIC ECH 仍继续被拒能触发熔断回退。
     */
    private fun markRefreshVerifiedWithoutConfigChange() {
        val rejected = runCatching {
            nativeBridge.getObservationSnapshot().quicRejectedCount
        }.getOrDefault(0L)
        synchronized(lock) {
            if (fallbackToPlainQuic) return
            lastRefreshVerifiedAtMs = clockMs()
            quicRejectedBaselineAfterRefresh = rejected
        }
    }

    private fun awaitRefreshFuture(
        future: CompletableFuture<RefreshResult>,
        cancelCheck: () -> Boolean,
    ): RefreshResult {
        fun fallbackSnapshot(): RefreshResult = synchronized(lock) {
            RefreshResult(
                canUseEch = !fallbackToPlainQuic,
                configUpdated = false,
                fallbackPlainQuic = fallbackToPlainQuic,
                source = currentSource,
                needEngineRotate = false,
            )
        }
        val deadline = clockMs() + TCP_EXCHANGE_TIMEOUT_MS + SYSTEM_DNS_TIMEOUT_MS + 1000L
        while (!future.isDone) {
            if (cancelCheck()) {
                return fallbackSnapshot()
            }
            val rem = deadline - clockMs()
            if (rem <= 0L) {
                return fallbackSnapshot()
            }
            try {
                return future.get(minOf(100L, rem), TimeUnit.MILLISECONDS)
            } catch (_: java.util.concurrent.TimeoutException) {
                // keep waiting
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return fallbackSnapshot()
            } catch (_: Throwable) {
                return fallbackSnapshot()
            }
        }
        return runCatching { future.get() }.getOrElse { fallbackSnapshot() }
    }

    companion object {
        private const val TAG = "CronetEchCoordinator"
        private const val TCP_EXCHANGE_HOST = "app-api.pixiv.net"
        private const val TCP_EXCHANGE_URL = "https://app-api.pixiv.net/v1/walkthrough/illusts"
        private const val TCP_EXCHANGE_USER_AGENT = "PixivAndroidApp/5.0.234"
        internal const val TCP_EXCHANGE_TIMEOUT_MS = 3500L
        internal const val SYSTEM_DNS_TIMEOUT_MS = 2500L
        internal const val DEFAULT_REFRESH_COOLDOWN_MS = 30_000L
        internal const val RECENT_REFRESH_WINDOW_MS = 15_000L

        private val tcpCallbackExecutor: ExecutorService by lazy {
            val counter = AtomicInteger(1)
            Executors.newFixedThreadPool(2) { r ->
                Thread(r, "cronet-ech-tcp-${counter.getAndIncrement()}").apply { isDaemon = true }
            }
        }

        private val tcpShutdownExecutor: ExecutorService by lazy {
            val counter = AtomicInteger(1)
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "cronet-ech-tcp-shutdown-${counter.getAndIncrement()}").apply { isDaemon = true }
            }
        }

        private val refreshRaceExecutor: ExecutorService by lazy {
            val counter = AtomicInteger(1)
            Executors.newCachedThreadPool { r ->
                Thread(r, "cronet-ech-race-${counter.getAndIncrement()}").apply { isDaemon = true }
            }
        }

        fun createDefault(context: Context): CronetEchCoordinator {
            val appContext = context.applicationContext ?: context
            val nativeBridge = object : NativeBridge {
                override fun ensureHooksInstalled(): Boolean = CronetEchNative.ensureHooksInstalled(appContext)
                override fun isAvailable(): Boolean = CronetEchNative.ensureHooksInstalled(appContext)
                override fun configure(
                    echEnabled: Boolean,
                    tcpEchEnabled: Boolean,
                    quicEchEnabled: Boolean,
                    echConfigList: ByteArray?,
                ) {
                    CronetEchNative.configure(echEnabled, tcpEchEnabled, quicEchEnabled, echConfigList)
                }

                override fun setTcpProbeConfigOverride(echConfigList: ByteArray?) {
                    CronetEchNative.setTcpProbeConfigOverride(echConfigList)
                }

                override fun setQuicProbeConfigOverride(echConfigList: ByteArray?) {
                    CronetEchNative.setQuicProbeConfigOverride(echConfigList)
                }

                override fun setQuicAllowCfFallback(allow: Boolean) {
                    CronetEchNative.setQuicAllowCfFallback(allow)
                }

                override fun getLastRetryConfigs(): ByteArray? = CronetEchNative.getLastRetryConfigs()
                override fun getQuicRetryConfigs(): ByteArray? = CronetEchNative.getQuicRetryConfigs()
                override fun getTcpRetryConfigs(): ByteArray? = CronetEchNative.getTcpRetryConfigs()

                override fun getLastSslError(): String? = CronetEchNative.getLastSslError()

                override fun getObservationSnapshot(): CronetEchNative.ObservationSnapshot =
                    CronetEchNative.getObservationSnapshot()
            }
            val tcpRunner = object : TcpExchangeRunner {
                override fun runExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): TcpExchangeOutcome = runDedicatedExchange(
                    context = appContext,
                    edgeIp = edgeIp,
                    useQuic = false,
                    timeoutMs = timeoutMs,
                    cancelCheck = cancelCheck,
                )

                override fun runQuicExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): TcpExchangeOutcome = runDedicatedExchange(
                    context = appContext,
                    edgeIp = edgeIp,
                    useQuic = true,
                    timeoutMs = timeoutMs,
                    cancelCheck = cancelCheck,
                )
            }
            val dnsFallback = object : SystemDnsFallback {
                override fun queryEchConfig(timeoutMs: Long, cancelCheck: () -> Boolean): ByteArray? =
                    SystemDnsEchResolver.queryEchConfigListBlocking(
                        context = appContext,
                        timeoutMs = timeoutMs,
                        cancelCheck = cancelCheck,
                    )
            }
            return CronetEchCoordinator(
                nativeBridge = nativeBridge,
                persistence = CronetEchConfigStore.MmkvPersistence(),
                tcpExchangeRunner = tcpRunner,
                systemDnsFallback = dnsFallback,
                preflightNativeHooks = { preflightCronetLibraryForHooks(appContext) },
            )
        }

        @Suppress("DEPRECATION")
        private fun preflightCronetLibraryForHooks(context: Context): Boolean {
            if (CronetEchNative.ensureHooksInstalled(context)) return true
            if (!CronetEchNative.isArm64Device()) return false
            val engine = runCatching {
                org.chromium.net.ExperimentalCronetEngine.Builder(context)
                    .enableQuic(false)
                    .build()
            }.getOrNull() ?: return false
            val installed = CronetEchNative.ensureHooksInstalled(context)
            tcpShutdownExecutor.execute {
                runCatching { engine.shutdown() }
            }
            return installed
        }

        @Suppress("DEPRECATION")
        private fun runDedicatedExchange(
            context: Context,
            edgeIp: String,
            useQuic: Boolean,
            timeoutMs: Long,
            cancelCheck: () -> Boolean,
        ): TcpExchangeOutcome {
            if (cancelCheck()) {
                return TcpExchangeOutcome(null, null, "cancelled")
            }
            val builder = org.chromium.net.ExperimentalCronetEngine.Builder(context)
                .enableQuic(useQuic)
                .enableHttp2(true)
            if (useQuic) {
                builder.addQuicHint(TCP_EXCHANGE_HOST, 443, 443)
                builder.setExperimentalOptions(CronetEdgeRouter.buildExperimentalOptions(edgeIp))
            } else {
                val rules = CronetEdgeRouter.buildHostResolverRules(edgeIp)
                builder.setExperimentalOptions("{\"HostResolverRules\":{\"host_resolver_rules\":\"$rules\"}}")
            }
            val engine = builder.build()
            CronetEchNative.ensureHooksInstalled(context)

            val infoRef = AtomicReference<UrlResponseInfo?>(null)
            val errorRef = AtomicReference<Throwable?>(null)
            val latch = CountDownLatch(1)
            val shutdownSubmitted = java.util.concurrent.atomic.AtomicBoolean(false)

            fun scheduleShutdown() {
                if (shutdownSubmitted.compareAndSet(false, true)) {
                    tcpShutdownExecutor.execute {
                        runCatching { engine.shutdown() }
                    }
                }
            }

            var started = false
            try {
                val req = engine.newUrlRequestBuilder(
                    TCP_EXCHANGE_URL,
                    object : UrlRequest.Callback() {
                        override fun onRedirectReceived(
                            req: UrlRequest,
                            info: UrlResponseInfo,
                            newLocationUrl: String,
                        ) {
                            infoRef.compareAndSet(null, info)
                            req.cancel()
                        }

                        override fun onResponseStarted(req: UrlRequest, info: UrlResponseInfo) {
                            infoRef.compareAndSet(null, info)
                            req.cancel()
                        }

                        override fun onReadCompleted(
                            req: UrlRequest,
                            info: UrlResponseInfo,
                            byteBuffer: ByteBuffer,
                        ) {
                            req.cancel()
                        }

                        override fun onSucceeded(req: UrlRequest, info: UrlResponseInfo) {
                            infoRef.compareAndSet(null, info)
                            latch.countDown()
                            scheduleShutdown()
                        }

                        override fun onFailed(
                            req: UrlRequest,
                            info: UrlResponseInfo?,
                            error: CronetException,
                        ) {
                            errorRef.compareAndSet(null, error)
                            latch.countDown()
                            scheduleShutdown()
                        }

                        override fun onCanceled(req: UrlRequest, info: UrlResponseInfo?) {
                            if (info != null) infoRef.compareAndSet(null, info)
                            latch.countDown()
                            scheduleShutdown()
                        }
                    },
                    tcpCallbackExecutor,
                )
                    .setHttpMethod("GET")
                    .addHeader("User-Agent", TCP_EXCHANGE_USER_AGENT)
                    .build()

                req.start()
                started = true
                val deadline = SystemClock.elapsedRealtime() + timeoutMs
                while (latch.count > 0L) {
                    if (cancelCheck()) {
                        req.cancel()
                        break
                    }
                    val rem = deadline - SystemClock.elapsedRealtime()
                    if (rem <= 0L) {
                        req.cancel()
                        break
                    }
                    try {
                        latch.await(minOf(100L, rem), TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        req.cancel()
                        Thread.currentThread().interrupt()
                        break
                    }
                }
                if (latch.count > 0L) {
                    runCatching { latch.await(300L, TimeUnit.MILLISECONDS) }
                }
                if (latch.count == 0L) {
                    scheduleShutdown()
                }
            } finally {
                if (!started) {
                    scheduleShutdown()
                }
            }

            val info = infoRef.get()
            if (info != null) {
                return TcpExchangeOutcome(info.httpStatusCode, info.negotiatedProtocol, null)
            }
            val err = errorRef.get()
            return TcpExchangeOutcome(
                httpCode = null,
                protocol = null,
                error = err?.message ?: if (cancelCheck()) "cancelled" else "timeout",
            )
        }
    }
}
