package ceui.lisa.http

import java.io.File
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandlerFactory
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.chromium.net.CronetEngine
import org.chromium.net.UrlRequest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CronetEchCoordinatorTest {

    private class FakeCronetEngine : CronetEngine() {
        override fun getVersionString(): String = "fake"
        override fun shutdown() {}
        override fun startNetLogToFile(fileName: String?, logAll: Boolean) {}
        override fun stopNetLog() {}
        override fun getGlobalMetricsDeltas(): ByteArray = ByteArray(0)
        override fun openConnection(url: URL?): URLConnection = throw UnsupportedOperationException()
        override fun createURLStreamHandlerFactory(): URLStreamHandlerFactory = throw UnsupportedOperationException()
        override fun newUrlRequestBuilder(
            url: String?,
            callback: UrlRequest.Callback?,
            executor: Executor?,
        ): UrlRequest.Builder = throw UnsupportedOperationException()
    }

    private class FakeNativeBridge(
        private val hooksAvailable: Boolean = true,
    ) : CronetEchCoordinator.NativeBridge {
        var lastEchEnabled = false
        var lastTcpEnabled = false
        var lastQuicEnabled = false
        var lastConfiguredBytes: ByteArray? = null
        var lastTcpProbeOverride: ByteArray? = null
        var sawTcpProbeOverrideDuringExchange = false
        var lastQuicProbeOverride: ByteArray? = null
        var sawQuicProbeOverrideDuringExchange = false
        var lastQuicAllowCfFallback = false
        var sawQuicAllowCfFallbackDuringRace = false
        var retryBytes: ByteArray? = null
        var quicRetryBytes: ByteArray? = null
        var tcpRetryBytes: ByteArray? = null
        var snapshot = CronetEchNative.ObservationSnapshot(0L, 0L, false, false, false, 0L, 0L, 0L, 0L)

        override fun ensureHooksInstalled(): Boolean = hooksAvailable
        override fun isAvailable(): Boolean = hooksAvailable
        override fun configure(
            echEnabled: Boolean,
            tcpEchEnabled: Boolean,
            quicEchEnabled: Boolean,
            echConfigList: ByteArray?,
        ) {
            lastEchEnabled = echEnabled
            lastTcpEnabled = tcpEchEnabled
            lastQuicEnabled = quicEchEnabled
            lastConfiguredBytes = echConfigList?.copyOf()
        }

        override fun setTcpProbeConfigOverride(echConfigList: ByteArray?) {
            lastTcpProbeOverride = echConfigList?.copyOf()
        }

        override fun setQuicProbeConfigOverride(echConfigList: ByteArray?) {
            lastQuicProbeOverride = echConfigList?.copyOf()
        }

        override fun setQuicAllowCfFallback(allow: Boolean) {
            lastQuicAllowCfFallback = allow
            if (allow) {
                sawQuicAllowCfFallbackDuringRace = true
            }
        }

        override fun getLastRetryConfigs(): ByteArray? = retryBytes?.copyOf()
        override fun getQuicRetryConfigs(): ByteArray? = (quicRetryBytes ?: retryBytes)?.copyOf()
        override fun getTcpRetryConfigs(): ByteArray? = (tcpRetryBytes ?: retryBytes)?.copyOf()
        override fun getObservationSnapshot(): CronetEchNative.ObservationSnapshot = snapshot
    }

    private class InMemoryPersistence : CronetEchConfigStore.Persistence {
        var stored: CronetEchConfigStore.StoredEchConfig? = null
        override fun load(): CronetEchConfigStore.StoredEchConfig? = stored
        override fun save(bytes: ByteArray, source: String, updatedAtMs: Long) {
            stored = CronetEchConfigStore.StoredEchConfig(bytes.copyOf(), source, updatedAtMs)
        }
        override fun clear() {
            stored = null
        }
    }

    private fun makeEchConfigList(configId: Byte): ByteArray {
        val seed = CronetEchConfigStore.seedBytes().copyOf()
        seed[6] = configId
        return seed
    }

    @Test
    fun `TCP fallback can adopt a captured config once without starting a refresh probe`() {
        val native = FakeNativeBridge()
        val persistence = InMemoryPersistence()
        val freshConfig = makeEchConfigList(0x42.toByte())
        val coordinator = CronetEchCoordinator(
            nativeBridge = native,
            persistence = persistence,
            tcpExchangeRunner = object : CronetEchCoordinator.TcpExchangeRunner {
                override fun runExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): CronetEchCoordinator.TcpExchangeOutcome = error("Unexpected TCP probe")
            },
            systemDnsFallback = object : CronetEchCoordinator.SystemDnsFallback {
                override fun queryEchConfig(timeoutMs: Long, cancelCheck: () -> Boolean): ByteArray? =
                    error("Unexpected DNS probe")
            },
            tryEchEnabledProvider = { true },
            clockMs = { 1000L },
        )

        native.retryBytes = byteArrayOf(0, 3, 0, 0, 0)
        native.snapshot = native.snapshot.copy(retrySeq = 1L, quicRejectedCount = 1L, lastRetryIsQuic = true)
        assertFalse(coordinator.applyPendingRetryConfig())
        assertEquals(null, persistence.stored)

        native.retryBytes = freshConfig
        native.snapshot = native.snapshot.copy(retrySeq = 2L, tcpRejectedCount = 1L, lastRetryIsQuic = false)
        assertTrue(coordinator.applyPendingRetryConfig())
        assertArrayEquals(freshConfig, persistence.stored?.bytes)
        assertEquals(CronetEchConfigStore.SOURCE_TCP_RETRY, persistence.stored?.source)
        assertArrayEquals(freshConfig, native.lastConfiguredBytes)
        assertFalse(coordinator.applyPendingRetryConfig())
    }

    @Test
    fun `QUIC ECH rejection retry_configs is adopted with quic_retry source`() {
        val native = FakeNativeBridge()
        val persistence = InMemoryPersistence()
        val freshConfig = makeEchConfigList(0x43.toByte())
        val coordinator = CronetEchCoordinator(
            nativeBridge = native,
            persistence = persistence,
            tcpExchangeRunner = object : CronetEchCoordinator.TcpExchangeRunner {
                override fun runExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): CronetEchCoordinator.TcpExchangeOutcome = error("Unexpected TCP probe")
            },
            systemDnsFallback = object : CronetEchCoordinator.SystemDnsFallback {
                override fun queryEchConfig(timeoutMs: Long, cancelCheck: () -> Boolean): ByteArray? =
                    error("Unexpected DNS probe")
            },
            tryEchEnabledProvider = { true },
            clockMs = { 1000L },
        )

        native.retryBytes = freshConfig
        native.snapshot = native.snapshot.copy(retrySeq = 1L, quicRejectedCount = 1L, lastRetryIsQuic = true)
        assertTrue(coordinator.applyPendingRetryConfig())
        assertArrayEquals(freshConfig, persistence.stored?.bytes)
        assertEquals(CronetEchConfigStore.SOURCE_QUIC_RETRY, persistence.stored?.source)
        assertArrayEquals(freshConfig, native.lastConfiguredBytes)
    }

    @Test
    fun `QUIC retry slot wins over newer TCP capture when both are unconsumed`() {
        val native = FakeNativeBridge()
        val persistence = InMemoryPersistence()
        val quicConfig = makeEchConfigList(0x51.toByte())
        val tcpConfig = makeEchConfigList(0x52.toByte())
        val coordinator = CronetEchCoordinator(
            nativeBridge = native,
            persistence = persistence,
            tcpExchangeRunner = object : CronetEchCoordinator.TcpExchangeRunner {
                override fun runExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): CronetEchCoordinator.TcpExchangeOutcome = error("Unexpected TCP probe")
            },
            systemDnsFallback = object : CronetEchCoordinator.SystemDnsFallback {
                override fun queryEchConfig(timeoutMs: Long, cancelCheck: () -> Boolean): ByteArray? =
                    error("Unexpected DNS probe")
            },
            tryEchEnabledProvider = { true },
            clockMs = { 1000L },
        )

        native.quicRetryBytes = quicConfig
        native.tcpRetryBytes = tcpConfig
        native.snapshot = native.snapshot.copy(
            retrySeq = 2L,
            quicRejectedCount = 1L,
            tcpRejectedCount = 1L,
            lastRetryIsQuic = false,
            quicRetrySeq = 1L,
            tcpRetrySeq = 2L,
        )
        assertTrue(coordinator.applyPendingRetryConfig())
        assertArrayEquals(quicConfig, persistence.stored?.bytes)
        assertEquals(CronetEchConfigStore.SOURCE_QUIC_RETRY, persistence.stored?.source)
        assertArrayEquals(quicConfig, native.lastConfiguredBytes)
        assertFalse(coordinator.applyPendingRetryConfig())
    }

    @Test
    fun `TCP retry slot is used when QUIC slot has no new capture`() {
        val native = FakeNativeBridge()
        val persistence = InMemoryPersistence()
        val coordinator = CronetEchCoordinator(
            nativeBridge = native,
            persistence = persistence,
            tcpExchangeRunner = object : CronetEchCoordinator.TcpExchangeRunner {
                override fun runExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): CronetEchCoordinator.TcpExchangeOutcome = error("Unexpected TCP probe")
            },
            systemDnsFallback = object : CronetEchCoordinator.SystemDnsFallback {
                override fun queryEchConfig(timeoutMs: Long, cancelCheck: () -> Boolean): ByteArray? =
                    error("Unexpected DNS probe")
            },
            tryEchEnabledProvider = { true },
            clockMs = { 1000L },
        )

        native.quicRetryBytes = makeEchConfigList(0x54.toByte())
        native.tcpRetryBytes = makeEchConfigList(0x53.toByte())
        native.snapshot = native.snapshot.copy(
            retrySeq = 1L,
            quicRejectedCount = 1L,
            lastRetryIsQuic = true,
            quicRetrySeq = 1L,
        )
        assertTrue(coordinator.applyPendingRetryConfig())
        assertEquals(CronetEchConfigStore.SOURCE_QUIC_RETRY, persistence.stored?.source)
        assertFalse(coordinator.applyPendingRetryConfig())

        val nextTcpConfig = makeEchConfigList(0x55.toByte())
        native.tcpRetryBytes = nextTcpConfig
        native.snapshot = native.snapshot.copy(
            retrySeq = 2L,
            tcpRejectedCount = 1L,
            lastRetryIsQuic = false,
            tcpRetrySeq = 2L,
        )
        assertTrue(coordinator.applyPendingRetryConfig())
        assertArrayEquals(nextTcpConfig, persistence.stored?.bytes)
        assertEquals(CronetEchConfigStore.SOURCE_TCP_RETRY, persistence.stored?.source)
    }

    @Test
    fun `primary TCP retry_configs refreshes and persists new ECH config without hitting DNS fallback`() {
        val native = FakeNativeBridge()
        val persistence = InMemoryPersistence()
        val freshConfig = makeEchConfigList(0x42.toByte())
        var dnsCalled = false

        val coordinator = CronetEchCoordinator(
            nativeBridge = native,
            persistence = persistence,
            tcpExchangeRunner = object : CronetEchCoordinator.TcpExchangeRunner {
                override fun runExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): CronetEchCoordinator.TcpExchangeOutcome {
                    native.retryBytes = freshConfig
                    native.snapshot = native.snapshot.copy(retrySeq = 1L, tcpRejectedCount = 1L)
                    return CronetEchCoordinator.TcpExchangeOutcome(null, null, "ERR_ECH_NOT_NEGOTIATED")
                }
            },
            systemDnsFallback = object : CronetEchCoordinator.SystemDnsFallback {
                override fun queryEchConfig(timeoutMs: Long, cancelCheck: () -> Boolean): ByteArray? {
                    dnsCalled = true
                    return null
                }
            },
            tryEchEnabledProvider = { true },
            clockMs = { 1000L },
            wallClockMs = { 1_700_000_000_000L },
        )

        val res = coordinator.refreshEchConfig("104.18.42.239", force = true)
        assertTrue(res.canUseEch)
        assertTrue(res.configUpdated)
        assertFalse(res.fallbackPlainQuic)
        assertEquals(CronetEchConfigStore.SOURCE_TCP_RETRY, res.source)
        assertFalse(dnsCalled)
        assertArrayEquals(freshConfig, native.lastConfiguredBytes)
        assertTrue(native.lastQuicEnabled)
        assertArrayEquals(freshConfig, persistence.stored?.bytes)
        assertEquals(CronetEchConfigStore.SOURCE_TCP_RETRY, persistence.stored?.source)
    }

    @Test
    fun `system DNS HTTPS fallback takes over when primary TCP exchange fails`() {
        val native = FakeNativeBridge()
        val persistence = InMemoryPersistence()
        val dnsConfig = makeEchConfigList(0x77.toByte())

        val coordinator = CronetEchCoordinator(
            nativeBridge = native,
            persistence = persistence,
            tcpExchangeRunner = object : CronetEchCoordinator.TcpExchangeRunner {
                override fun runExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): CronetEchCoordinator.TcpExchangeOutcome =
                    CronetEchCoordinator.TcpExchangeOutcome(null, null, "tcp timeout")
            },
            systemDnsFallback = object : CronetEchCoordinator.SystemDnsFallback {
                override fun queryEchConfig(timeoutMs: Long, cancelCheck: () -> Boolean): ByteArray? = dnsConfig
            },
            tryEchEnabledProvider = { true },
            clockMs = { 1000L },
            wallClockMs = { 1_700_000_000_000L },
        )

        val res = coordinator.refreshEchConfig("104.18.42.239", force = true)
        assertTrue(res.canUseEch)
        assertTrue(res.configUpdated)
        assertFalse(res.fallbackPlainQuic)
        assertEquals(CronetEchConfigStore.SOURCE_SYSTEM_DNS, res.source)
        assertArrayEquals(dnsConfig, persistence.stored?.bytes)
        assertTrue(native.lastQuicEnabled)
    }

    @Test
    fun `falls back to plain QUIC when both TCP exchange and system DNS fail`() {
        val native = FakeNativeBridge()
        val persistence = InMemoryPersistence()
        val coordinator = CronetEchCoordinator(
            nativeBridge = native,
            persistence = persistence,
            tcpExchangeRunner = object : CronetEchCoordinator.TcpExchangeRunner {
                override fun runExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): CronetEchCoordinator.TcpExchangeOutcome =
                    CronetEchCoordinator.TcpExchangeOutcome(null, null, "tcp failed")
            },
            systemDnsFallback = object : CronetEchCoordinator.SystemDnsFallback {
                override fun queryEchConfig(timeoutMs: Long, cancelCheck: () -> Boolean): ByteArray? = null
            },
            tryEchEnabledProvider = { true },
            clockMs = { 1000L },
            wallClockMs = { 1_700_000_000_000L },
        )

        val res = coordinator.refreshEchConfig("104.18.42.239", force = true)
        assertFalse(res.canUseEch)
        assertTrue(res.fallbackPlainQuic)
        assertFalse(native.lastQuicEnabled)
        assertTrue(coordinator.getStatusSummary().fallbackPlainQuic)
    }

    @Test
    fun `CronetEdgeRouter rotates engine on QUIC ECH rejection and suppresses after consecutive failure`() {
        val native = FakeNativeBridge()
        val persistence = InMemoryPersistence()
        val freshConfig = makeEchConfigList(0x55.toByte())
        var clock = 1000L

        val coordinator = CronetEchCoordinator(
            nativeBridge = native,
            persistence = persistence,
            tcpExchangeRunner = object : CronetEchCoordinator.TcpExchangeRunner {
                override fun runExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): CronetEchCoordinator.TcpExchangeOutcome {
                    native.retryBytes = freshConfig
                    native.snapshot = native.snapshot.copy(retrySeq = 1L)
                    return CronetEchCoordinator.TcpExchangeOutcome(null, null, "retry")
                }
            },
            systemDnsFallback = object : CronetEchCoordinator.SystemDnsFallback {
                override fun queryEchConfig(timeoutMs: Long, cancelCheck: () -> Boolean): ByteArray? = null
            },
            tryEchEnabledProvider = { true },
            clockMs = { clock },
            wallClockMs = { 1_700_000_000_000L },
        )

        val engineCreates = AtomicInteger(0)
        val router = CronetEdgeRouter(
            engineFactory = object : CronetEdgeRouter.EngineFactory {
                override fun create(edgeIp: String, storageDir: File?): CronetEngine {
                    engineCreates.incrementAndGet()
                    return FakeCronetEngine()
                }
            },
            edgeProbe = object : CronetEdgeRouter.EdgeProbe {
                override fun probe(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelSignal: AtomicBoolean,
                ): CronetEdgeRouter.ProbeAttempt =
                    CronetEdgeRouter.ProbeAttempt(edgeIp, 200, "h3", 20L)
            },
            dohIpProvider = object : CronetEdgeRouter.DohIpProvider {
                override fun fetchCandidateIps(timeoutMs: Long, cancelCheck: () -> Boolean): List<String> = emptyList()
            },
            preferredIpStore = object : CronetEdgeRouter.PreferredIpStore {
                override fun load(): String? = null
                override fun save(ip: String) {}
            },
            storageAllocator = object : CronetEdgeRouter.StorageAllocator {
                override fun allocate(): File? = null
                override fun release(dir: File?) {}
            },
            clockMs = { clock },
            userPreferredIpProvider = { "104.18.42.239" },
            echCoordinator = coordinator,
        )

        val first = router.acquireActiveEngine()!!
        first.release()
        assertEquals(1, engineCreates.get())

        val outcome1 = router.onTransportFailureWithEch("104.18.42.239", observedQuicEchRejected = true)
        assertTrue(outcome1.shouldRetryIdempotent)
        assertEquals(2, engineCreates.get())
        assertTrue(native.lastQuicEnabled)

        clock += 500L
        // 刷新后的新配置再次在 QUIC 路径被拒：原生拒绝计数增加。
        native.snapshot = native.snapshot.copy(quicRejectedCount = 1L)
        val outcome2 = router.onTransportFailureWithEch("104.18.42.239", observedQuicEchRejected = true)
        assertTrue(outcome2.shouldRetryIdempotent)
        assertEquals(3, engineCreates.get())
        assertFalse(native.lastQuicEnabled)
        assertTrue(coordinator.getStatusSummary().fallbackPlainQuic)
    }

    @Test
    fun `manual import, seed reset, and TCP exchange diagnostics work cleanly with or without tryEch`() {
        val native = FakeNativeBridge()
        val persistence = InMemoryPersistence()
        val customConfig = makeEchConfigList(0x2A.toByte())
        val serverLiveConfig = makeEchConfigList(0x6B.toByte())
        var tryEch = false
        var mode = "accepted"

        val coordinator = CronetEchCoordinator(
            nativeBridge = native,
            persistence = persistence,
            tcpExchangeRunner = object : CronetEchCoordinator.TcpExchangeRunner {
                override fun runExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): CronetEchCoordinator.TcpExchangeOutcome {
                    if (native.lastTcpProbeOverride != null) {
                        native.sawTcpProbeOverrideDuringExchange = true
                    }
                    return when (mode) {
                        "accepted" -> {
                            native.snapshot = native.snapshot.copy(
                                tcpAcceptedCount = native.snapshot.tcpAcceptedCount + 1L,
                            )
                            CronetEchCoordinator.TcpExchangeOutcome(200, "h2", null)
                        }
                        else -> {
                            native.retryBytes = serverLiveConfig
                            native.snapshot = native.snapshot.copy(
                                retrySeq = native.snapshot.retrySeq + 1L,
                                tcpRejectedCount = native.snapshot.tcpRejectedCount + 1L,
                            )
                            CronetEchCoordinator.TcpExchangeOutcome(null, null, "retry")
                        }
                    }
                }
            },
            systemDnsFallback = object : CronetEchCoordinator.SystemDnsFallback {
                override fun queryEchConfig(timeoutMs: Long, cancelCheck: () -> Boolean): ByteArray? = null
            },
            tryEchEnabledProvider = { tryEch },
            directConnectEnabledProvider = { true },
            clockMs = { 2000L },
            wallClockMs = { 1_700_000_123_000L },
        )

        // 1. Offline manual import while tryEch=false persists without forcing active QUIC ECH
        val imported = coordinator.applyManualConfig(customConfig)
        assertTrue(imported.applied)
        assertTrue(imported.updated)
        assertFalse(imported.needEngineRotate)
        assertEquals(CronetEchConfigStore.SOURCE_MANUAL_IMPORT, persistence.stored?.source)
        assertFalse(native.lastQuicEnabled)

        // 2. Enable tryEch -> TCP accepted without retry preserves config
        tryEch = true
        coordinator.onTryEchSettingChanged()
        val acceptedRes = coordinator.testTcpExchange("104.18.42.239", forceRetryProbe = false)
        assertEquals(CronetEchCoordinator.TcpExchangeOutcomeKind.ACCEPTED_WITHOUT_RETRY, acceptedRes.outcome)
        assertEquals(200, acceptedRes.httpCode)
        assertTrue(native.lastQuicEnabled)
        assertEquals(null, native.lastTcpProbeOverride)

        // 3. Force mismatched config_id probe -> captures server retry_configs without overwriting currentConfig
        mode = "retry"
        val probeRes = coordinator.testTcpExchange(
            edgeIp = "104.18.42.239",
            forceRetryProbe = true,
            applyRetryResult = false,
        )
        assertEquals(CronetEchCoordinator.TcpExchangeOutcomeKind.RETRY_CONFIGS_CAPTURED, probeRes.outcome)
        assertTrue(native.sawTcpProbeOverrideDuringExchange)
        assertEquals(null, native.lastTcpProbeOverride)
        assertFalse(probeRes.appliedToRuntime)
        assertArrayEquals(serverLiveConfig, probeRes.capturedBytes)
        assertArrayEquals(customConfig, coordinator.getConfigSnapshot().configBytes)

        // 4. Reset to preset seed
        val resetRes = coordinator.resetToSeedConfig()
        assertTrue(resetRes.applied)
        assertTrue(resetRes.needEngineRotate)
        assertEquals(CronetEchConfigStore.SOURCE_SEED, coordinator.getConfigSnapshot().source)
        assertArrayEquals(CronetEchConfigStore.seedBytes(), coordinator.getConfigSnapshot().configBytes)
    }

    @Test
    fun `QUIC retry_configs captured during handshake is reused directly without TCP exchange`() {
        val native = FakeNativeBridge()
        val persistence = InMemoryPersistence()
        val quicFreshConfig = makeEchConfigList(0x5A.toByte())
        var tcpCalled = false
        var dnsCalled = false

        val coordinator = CronetEchCoordinator(
            nativeBridge = native,
            persistence = persistence,
            tcpExchangeRunner = object : CronetEchCoordinator.TcpExchangeRunner {
                override fun runExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): CronetEchCoordinator.TcpExchangeOutcome {
                    tcpCalled = true
                    return CronetEchCoordinator.TcpExchangeOutcome(null, null, "tcp reset")
                }
            },
            systemDnsFallback = object : CronetEchCoordinator.SystemDnsFallback {
                override fun queryEchConfig(timeoutMs: Long, cancelCheck: () -> Boolean): ByteArray? {
                    dnsCalled = true
                    return null
                }
            },
            tryEchEnabledProvider = { true },
            clockMs = { 3000L },
            wallClockMs = { 1_700_000_200_000L },
        )

        // Simulate QUIC SSL_do_handshake failing with SSL_ERROR_SSL + retry_configs captured natively
        native.retryBytes = quicFreshConfig
        native.snapshot = native.snapshot.copy(
            retrySeq = 1L,
            quicRejectedCount = 1L,
            lastRetryIsQuic = true,
        )

        val res = coordinator.refreshEchConfig("104.18.42.239", force = true)
        assertTrue(res.canUseEch)
        assertTrue(res.configUpdated)
        assertTrue(res.needEngineRotate)
        assertFalse(res.fallbackPlainQuic)
        assertEquals(CronetEchConfigStore.SOURCE_QUIC_RETRY, res.source)
        assertFalse(tcpCalled)
        assertFalse(dnsCalled)
        assertArrayEquals(quicFreshConfig, native.lastConfiguredBytes)
        assertArrayEquals(quicFreshConfig, persistence.stored?.bytes)
        assertEquals(CronetEchConfigStore.SOURCE_QUIC_RETRY, persistence.stored?.source)
    }

    @Test
    fun `testQuicExchange accepts H3 and captures retry_configs under config_id mismatch probe`() {
        val native = FakeNativeBridge()
        val persistence = InMemoryPersistence()
        val quicServerConfig = makeEchConfigList(0x61.toByte())
        var mode = "accepted"

        val coordinator = CronetEchCoordinator(
            nativeBridge = native,
            persistence = persistence,
            tcpExchangeRunner = object : CronetEchCoordinator.TcpExchangeRunner {
                override fun runExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): CronetEchCoordinator.TcpExchangeOutcome =
                    CronetEchCoordinator.TcpExchangeOutcome(null, null, "unexpected tcp call")

                override fun runQuicExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): CronetEchCoordinator.TcpExchangeOutcome {
                    if (native.lastQuicProbeOverride != null) {
                        native.sawQuicProbeOverrideDuringExchange = true
                    }
                    return when (mode) {
                        "accepted" -> {
                            native.snapshot = native.snapshot.copy(
                                quicAcceptedCount = native.snapshot.quicAcceptedCount + 1L,
                            )
                            CronetEchCoordinator.TcpExchangeOutcome(200, "h3", null)
                        }
                        else -> {
                            native.retryBytes = quicServerConfig
                            native.snapshot = native.snapshot.copy(
                                retrySeq = native.snapshot.retrySeq + 1L,
                                quicRejectedCount = native.snapshot.quicRejectedCount + 1L,
                                lastRetryIsQuic = true,
                            )
                            CronetEchCoordinator.TcpExchangeOutcome(null, null, "ERR_SSL_PROTOCOL_ERROR")
                        }
                    }
                }
            },
            systemDnsFallback = object : CronetEchCoordinator.SystemDnsFallback {
                override fun queryEchConfig(timeoutMs: Long, cancelCheck: () -> Boolean): ByteArray? = null
            },
            tryEchEnabledProvider = { true },
            directConnectEnabledProvider = { true },
            clockMs = { 4000L },
            wallClockMs = { 1_700_000_300_000L },
        )

        val acceptedRes = coordinator.testQuicExchange("104.18.42.239", forceRetryProbe = false)
        assertTrue(acceptedRes.useQuic)
        assertEquals(CronetEchCoordinator.TcpExchangeOutcomeKind.ACCEPTED_WITHOUT_RETRY, acceptedRes.outcome)
        assertEquals(200, acceptedRes.httpCode)
        assertEquals("h3", acceptedRes.protocol)

        mode = "retry"
        val probeRes = coordinator.testQuicExchange(
            edgeIp = "104.18.42.239",
            forceRetryProbe = true,
            applyRetryResult = false,
        )
        assertTrue(probeRes.useQuic)
        assertEquals(CronetEchCoordinator.TcpExchangeOutcomeKind.RETRY_CONFIGS_CAPTURED, probeRes.outcome)
        assertTrue(native.sawQuicProbeOverrideDuringExchange)
        assertEquals(null, native.lastQuicProbeOverride)
        assertFalse(probeRes.appliedToRuntime)
        assertArrayEquals(quicServerConfig, probeRes.capturedBytes)
    }

    @Test
    fun `refreshEchConfig races QUIC and TCP concurrently and adopts earliest valid retry_configs`() {
        val native = FakeNativeBridge()
        val persistence = InMemoryPersistence()
        val quicFastConfig = makeEchConfigList(0x71.toByte())
        val tcpSlowConfig = makeEchConfigList(0x72.toByte())
        val tcpCancelledOrDelayed = java.util.concurrent.CountDownLatch(1)

        val coordinator = CronetEchCoordinator(
            nativeBridge = native,
            persistence = persistence,
            tcpExchangeRunner = object : CronetEchCoordinator.TcpExchangeRunner {
                override fun runExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): CronetEchCoordinator.TcpExchangeOutcome {
                    // Simulate TCP being slower or hitting middleman reset after QUIC already won
                    tcpCancelledOrDelayed.await(300, java.util.concurrent.TimeUnit.MILLISECONDS)
                    if (cancelCheck()) {
                        return CronetEchCoordinator.TcpExchangeOutcome(null, null, "cancelled")
                    }
                    native.retryBytes = tcpSlowConfig
                    native.snapshot = native.snapshot.copy(
                        retrySeq = native.snapshot.retrySeq + 1L,
                        tcpRejectedCount = native.snapshot.tcpRejectedCount + 1L,
                        lastRetryIsQuic = false,
                    )
                    return CronetEchCoordinator.TcpExchangeOutcome(null, null, "ERR_CONNECTION_RESET")
                }

                override fun runQuicExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): CronetEchCoordinator.TcpExchangeOutcome {
                    native.retryBytes = quicFastConfig
                    native.snapshot = native.snapshot.copy(
                        retrySeq = native.snapshot.retrySeq + 1L,
                        quicRejectedCount = native.snapshot.quicRejectedCount + 1L,
                        lastRetryIsQuic = true,
                    )
                    return CronetEchCoordinator.TcpExchangeOutcome(null, null, "ERR_QUIC_PROTOCOL_ERROR")
                }
            },
            systemDnsFallback = object : CronetEchCoordinator.SystemDnsFallback {
                override fun queryEchConfig(timeoutMs: Long, cancelCheck: () -> Boolean): ByteArray? = null
            },
            tryEchEnabledProvider = { true },
            directConnectEnabledProvider = { true },
            clockMs = { 5000L },
            wallClockMs = { 1_700_000_400_000L },
        )

        val res = coordinator.refreshEchConfig("172.64.145.17", force = true)
        tcpCancelledOrDelayed.countDown()

        assertTrue(res.canUseEch)
        assertTrue(res.configUpdated)
        assertTrue(res.needEngineRotate)
        assertFalse(res.fallbackPlainQuic)
        assertEquals(CronetEchConfigStore.SOURCE_QUIC_RETRY, res.source)
        assertTrue(native.sawQuicAllowCfFallbackDuringRace)
        assertFalse(native.lastQuicAllowCfFallback)
        assertArrayEquals(quicFastConfig, persistence.stored?.bytes)
        assertEquals(CronetEchConfigStore.SOURCE_QUIC_RETRY, persistence.stored?.source)
    }

    @Test
    fun `proactive refresh without fuse fallback keeps ECH active when exchange race fails`() {
        val native = FakeNativeBridge()
        val persistence = InMemoryPersistence()
        var dnsCalled = false
        val coordinator = CronetEchCoordinator(
            nativeBridge = native,
            persistence = persistence,
            tcpExchangeRunner = object : CronetEchCoordinator.TcpExchangeRunner {
                override fun runExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): CronetEchCoordinator.TcpExchangeOutcome =
                    CronetEchCoordinator.TcpExchangeOutcome(null, null, "ERR_CONNECTION_RESET")

                override fun runQuicExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): CronetEchCoordinator.TcpExchangeOutcome =
                    CronetEchCoordinator.TcpExchangeOutcome(null, null, "ERR_QUIC_PROTOCOL_ERROR")
            },
            systemDnsFallback = object : CronetEchCoordinator.SystemDnsFallback {
                override fun queryEchConfig(timeoutMs: Long, cancelCheck: () -> Boolean): ByteArray? {
                    dnsCalled = true
                    return null
                }
            },
            tryEchEnabledProvider = { true },
            clockMs = { 1000L },
        )

        val res = coordinator.refreshEchConfig(
            edgeIp = "104.18.42.239",
            force = true,
            allowFuseFallback = false,
        )
        assertFalse(res.canUseEch)
        assertFalse(res.configUpdated)
        assertFalse(res.fallbackPlainQuic)
        assertFalse(res.needEngineRotate)
        assertFalse(dnsCalled)
        assertTrue(native.lastQuicEnabled)
        assertFalse(coordinator.getStatusSummary().fallbackPlainQuic)
    }

    @Test
    fun `pending retry config identical to current reports SAME_AS_CURRENT and is consumed once`() {
        val native = FakeNativeBridge()
        val persistence = InMemoryPersistence()
        val coordinator = CronetEchCoordinator(
            nativeBridge = native,
            persistence = persistence,
            tcpExchangeRunner = object : CronetEchCoordinator.TcpExchangeRunner {
                override fun runExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): CronetEchCoordinator.TcpExchangeOutcome = error("Unexpected TCP probe")
            },
            systemDnsFallback = object : CronetEchCoordinator.SystemDnsFallback {
                override fun queryEchConfig(timeoutMs: Long, cancelCheck: () -> Boolean): ByteArray? =
                    error("Unexpected DNS probe")
            },
            tryEchEnabledProvider = { true },
            clockMs = { 1000L },
        )

        native.quicRetryBytes = CronetEchConfigStore.seedBytes()
        native.snapshot = native.snapshot.copy(
            retrySeq = 1L,
            quicRetrySeq = 1L,
            quicRejectedCount = 1L,
            lastRetryIsQuic = true,
        )
        assertEquals(
            CronetEchCoordinator.PendingRetryAdoption.SAME_AS_CURRENT,
            coordinator.adoptPendingRetryConfig(),
        )
        assertFalse(coordinator.applyPendingRetryConfig())
        assertEquals(
            CronetEchCoordinator.PendingRetryAdoption.NONE,
            coordinator.adoptPendingRetryConfig(),
        )
        assertEquals(null, persistence.stored)
    }

    @Test
    fun `stale rejection before recent refresh does not fuse ECH but a post-refresh rejection does`() {
        val native = FakeNativeBridge()
        val persistence = InMemoryPersistence()
        val freshConfig = makeEchConfigList(0x45.toByte())
        val coordinator = CronetEchCoordinator(
            nativeBridge = native,
            persistence = persistence,
            tcpExchangeRunner = object : CronetEchCoordinator.TcpExchangeRunner {
                override fun runExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): CronetEchCoordinator.TcpExchangeOutcome = error("Unexpected TCP probe")

                override fun runQuicExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): CronetEchCoordinator.TcpExchangeOutcome = error("Unexpected QUIC probe")
            },
            systemDnsFallback = object : CronetEchCoordinator.SystemDnsFallback {
                override fun queryEchConfig(timeoutMs: Long, cancelCheck: () -> Boolean): ByteArray? =
                    error("Unexpected DNS probe")
            },
            tryEchEnabledProvider = { true },
            clockMs = { 1000L },
        )

        native.quicRetryBytes = freshConfig
        native.snapshot = native.snapshot.copy(
            retrySeq = 1L,
            quicRetrySeq = 1L,
            quicRejectedCount = 1L,
            lastRetryIsQuic = true,
        )
        assertEquals(
            CronetEchCoordinator.PendingRetryAdoption.UPDATED,
            coordinator.adoptPendingRetryConfig(),
        )
        assertTrue(coordinator.wasRecentlyRefreshed())
        // 并发请求看到的是刷新前那一次拒绝（计数仍为 1），不能据此熔断 ECH。
        assertNull(coordinator.tryFuseAfterRecentRefresh())
        assertFalse(coordinator.getStatusSummary().fallbackPlainQuic)
        assertTrue(native.lastQuicEnabled)

        // 刷新后的新配置仍被拒（拒绝计数增加）才熔断回普通 QUIC。
        native.snapshot = native.snapshot.copy(
            obsSeq = 2L,
            quicRejectedCount = 2L,
            lastRejected = true,
            lastIsQuic = true,
        )
        assertNotNull(coordinator.tryFuseAfterRecentRefresh())
        assertNull(coordinator.tryFuseAfterRecentRefresh())
        assertTrue(coordinator.getStatusSummary().fallbackPlainQuic)
        assertFalse(native.lastQuicEnabled)
    }

    @Test
    fun `proactive refresh ignores TCP-only acceptance and applies independent proactive cooldown`() {
        val native = FakeNativeBridge()
        val persistence = InMemoryPersistence()
        val quicCalls = AtomicInteger(0)
        val tcpCalls = AtomicInteger(0)
        var clock = 1000L

        val coordinator = CronetEchCoordinator(
            nativeBridge = native,
            persistence = persistence,
            tcpExchangeRunner = object : CronetEchCoordinator.TcpExchangeRunner {
                override fun runExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): CronetEchCoordinator.TcpExchangeOutcome {
                    tcpCalls.incrementAndGet()
                    // TCP 确认旧配置仍有效，但未产生新 retry_configs
                    native.snapshot = native.snapshot.copy(
                        tcpAcceptedCount = native.snapshot.tcpAcceptedCount + 1L,
                    )
                    return CronetEchCoordinator.TcpExchangeOutcome(200, "h2", null)
                }

                override fun runQuicExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): CronetEchCoordinator.TcpExchangeOutcome {
                    quicCalls.incrementAndGet()
                    return CronetEchCoordinator.TcpExchangeOutcome(null, null, "ERR_QUIC_PROTOCOL_ERROR")
                }
            },
            systemDnsFallback = object : CronetEchCoordinator.SystemDnsFallback {
                override fun queryEchConfig(timeoutMs: Long, cancelCheck: () -> Boolean): ByteArray? =
                    error("Proactive mode must not hit DNS fallback")
            },
            tryEchEnabledProvider = { true },
            clockMs = { clock },
        )

        val first = coordinator.refreshEchConfig("104.18.42.239", force = false, allowFuseFallback = false)
        assertFalse(first.canUseEch)
        assertFalse(first.fallbackPlainQuic)
        assertFalse(first.needEngineRotate)
        assertEquals(1, quicCalls.get())
        assertEquals(1, tcpCalls.get())

        // 冷却期内再次主动探测直接跳过，不再反复建双引擎阻塞；但不影响 ECH 激活态。
        clock += 5_000L
        val throttled = coordinator.refreshEchConfig("104.18.42.239", force = false, allowFuseFallback = false)
        assertFalse(throttled.canUseEch)
        assertFalse(throttled.fallbackPlainQuic)
        assertEquals(1, quicCalls.get())
        assertEquals(1, tcpCalls.get())
        assertTrue(coordinator.isQuicEchActive())

        // 明确的 ECH 拒绝（allowFuseFallback = true, force = true）不受主动探测冷却阻塞。
        val explicit = coordinator.refreshEchConfig("104.18.42.239", force = true, allowFuseFallback = true)
        assertTrue(explicit.canUseEch)
        assertEquals(2, tcpCalls.get())
    }

    @Test
    fun `diagnostic QUIC and TCP exchange probes only consume retry_configs from their own transport slot`() {
        val native = FakeNativeBridge()
        val persistence = InMemoryPersistence()
        val tcpConfig = makeEchConfigList(0x7A.toByte())
        val quicConfig = makeEchConfigList(0x7B.toByte())

        val coordinator = CronetEchCoordinator(
            nativeBridge = native,
            persistence = persistence,
            tcpExchangeRunner = object : CronetEchCoordinator.TcpExchangeRunner {
                override fun runExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): CronetEchCoordinator.TcpExchangeOutcome {
                    // 后台 QUIC 产生了一条 retry，而本次 TCP 探测失败无 retry
                    native.quicRetryBytes = quicConfig
                    native.snapshot = native.snapshot.copy(
                        retrySeq = 2L,
                        quicRetrySeq = 2L,
                        quicRejectedCount = 1L,
                        lastRetryIsQuic = true,
                    )
                    return CronetEchCoordinator.TcpExchangeOutcome(null, null, "ERR_CONNECTION_RESET")
                }

                override fun runQuicExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): CronetEchCoordinator.TcpExchangeOutcome {
                    // 后台 TCP 产生了一条 retry，而本次 QUIC 探测失败无 retry
                    native.tcpRetryBytes = tcpConfig
                    native.snapshot = native.snapshot.copy(
                        retrySeq = 1L,
                        tcpRetrySeq = 1L,
                        tcpRejectedCount = 1L,
                        lastRetryIsQuic = false,
                    )
                    return CronetEchCoordinator.TcpExchangeOutcome(null, null, "ERR_QUIC_PROTOCOL_ERROR")
                }
            },
            systemDnsFallback = object : CronetEchCoordinator.SystemDnsFallback {
                override fun queryEchConfig(timeoutMs: Long, cancelCheck: () -> Boolean): ByteArray? = null
            },
            tryEchEnabledProvider = { true },
            clockMs = { 1000L },
        )

        val quicRes = coordinator.testQuicExchange("104.18.42.239", forceRetryProbe = true, applyRetryResult = false)
        assertEquals(CronetEchCoordinator.TcpExchangeOutcomeKind.REQUEST_FAILED, quicRes.outcome)
        assertEquals(null, quicRes.capturedBytes)

        val tcpRes = coordinator.testTcpExchange("104.18.42.239", forceRetryProbe = true, applyRetryResult = false)
        assertEquals(CronetEchCoordinator.TcpExchangeOutcomeKind.REQUEST_FAILED, tcpRes.outcome)
        assertEquals(null, tcpRes.capturedBytes)
    }

    @Test
    fun `follower awaiting stuck leader refresh returns after timeout instead of blocking forever`() {
        val native = FakeNativeBridge()
        val persistence = InMemoryPersistence()
        val leaderEntered = java.util.concurrent.CountDownLatch(1)
        val releaseLeader = java.util.concurrent.CountDownLatch(1)
        val clock = java.util.concurrent.atomic.AtomicLong(1000L)

        val coordinator = CronetEchCoordinator(
            nativeBridge = native,
            persistence = persistence,
            tcpExchangeRunner = object : CronetEchCoordinator.TcpExchangeRunner {
                override fun runExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): CronetEchCoordinator.TcpExchangeOutcome {
                    leaderEntered.countDown()
                    releaseLeader.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    return CronetEchCoordinator.TcpExchangeOutcome(null, null, "stuck")
                }

                override fun runQuicExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): CronetEchCoordinator.TcpExchangeOutcome {
                    leaderEntered.countDown()
                    releaseLeader.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    return CronetEchCoordinator.TcpExchangeOutcome(null, null, "stuck")
                }
            },
            systemDnsFallback = object : CronetEchCoordinator.SystemDnsFallback {
                override fun queryEchConfig(timeoutMs: Long, cancelCheck: () -> Boolean): ByteArray? = null
            },
            tryEchEnabledProvider = { true },
            clockMs = { clock.getAndAdd(10_000L) },
        )

        val leaderThread = Thread {
            coordinator.refreshEchConfig("104.18.42.239", force = true)
        }
        leaderThread.start()
        assertTrue(leaderEntered.await(2, java.util.concurrent.TimeUnit.SECONDS))

        val followerFinished = java.util.concurrent.CountDownLatch(1)
        var followerResult: CronetEchCoordinator.RefreshResult? = null
        val followerThread = Thread {
            followerResult = coordinator.refreshEchConfig("104.18.42.239", force = true)
            followerFinished.countDown()
        }
        followerThread.start()
        try {
            assertTrue(
                "Follower must return after deadline instead of calling unbounded future.get()",
                followerFinished.await(1, java.util.concurrent.TimeUnit.SECONDS),
            )
            assertFalse(followerResult!!.needEngineRotate)
        } finally {
            releaseLeader.countDown()
            leaderThread.join(2000L)
            followerThread.join(2000L)
        }
    }

    @Test
    fun `identical ECH config bytes are treated as not updated across manual probe race and DNS paths`() {
        val native = FakeNativeBridge()
        var saveCount = 0
        val baseConfig = makeEchConfigList(0x33.toByte())
        val persistence = object : CronetEchConfigStore.Persistence {
            var stored: CronetEchConfigStore.StoredEchConfig? =
                CronetEchConfigStore.StoredEchConfig(baseConfig.copyOf(), CronetEchConfigStore.SOURCE_QUIC_RETRY, 100L)

            override fun load(): CronetEchConfigStore.StoredEchConfig? = stored
            override fun save(bytes: ByteArray, source: String, updatedAtMs: Long) {
                saveCount++
                stored = CronetEchConfigStore.StoredEchConfig(bytes.copyOf(), source, updatedAtMs)
            }
            override fun clear() {
                stored = null
            }
        }
        var raceMode = "retry"
        var clock = 1000L
        var wallClock = 1_700_000_000_000L

        val coordinator = CronetEchCoordinator(
            nativeBridge = native,
            persistence = persistence,
            tcpExchangeRunner = object : CronetEchCoordinator.TcpExchangeRunner {
                override fun runExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): CronetEchCoordinator.TcpExchangeOutcome = when (raceMode) {
                    "retry" -> {
                        native.tcpRetryBytes = baseConfig.copyOf()
                        native.snapshot = native.snapshot.copy(
                            retrySeq = native.snapshot.retrySeq + 1L,
                            tcpRetrySeq = native.snapshot.retrySeq + 1L,
                            tcpRejectedCount = native.snapshot.tcpRejectedCount + 1L,
                            lastRetryIsQuic = false,
                        )
                        CronetEchCoordinator.TcpExchangeOutcome(null, null, "retry")
                    }
                    else -> CronetEchCoordinator.TcpExchangeOutcome(null, null, "failed")
                }

                override fun runQuicExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): CronetEchCoordinator.TcpExchangeOutcome =
                    CronetEchCoordinator.TcpExchangeOutcome(null, null, "failed")
            },
            systemDnsFallback = object : CronetEchCoordinator.SystemDnsFallback {
                override fun queryEchConfig(timeoutMs: Long, cancelCheck: () -> Boolean): ByteArray? =
                    baseConfig.copyOf()
            },
            tryEchEnabledProvider = { true },
            directConnectEnabledProvider = { true },
            clockMs = { clock },
            wallClockMs = { wallClock },
        )

        // 1. Manual import with identical bytes
        val manualRes = coordinator.applyManualConfig(baseConfig.copyOf())
        assertTrue(manualRes.applied)
        assertFalse(manualRes.updated)
        assertFalse(manualRes.needEngineRotate)
        assertEquals(CronetEchConfigStore.SOURCE_QUIC_RETRY, manualRes.source)
        assertEquals(0, saveCount)
        assertFalse(coordinator.wasRecentlyRefreshed())

        // 2. Diagnostic exchange returning identical retry_configs
        val probeRes = coordinator.testTcpExchange("104.18.42.239", forceRetryProbe = false, applyRetryResult = true)
        assertEquals(CronetEchCoordinator.TcpExchangeOutcomeKind.RETRY_CONFIGS_CAPTURED, probeRes.outcome)
        assertTrue(probeRes.matchesCurrent)
        assertFalse(probeRes.updated)
        assertFalse(probeRes.appliedToRuntime)
        assertEquals(0, saveCount)
        assertFalse(coordinator.wasRecentlyRefreshed())

        // 3. Concurrent race returning identical retry_configs
        clock += 1000L
        wallClock += 1000L
        val raceRes = coordinator.refreshEchConfig("104.18.42.239", force = true)
        assertTrue(raceRes.canUseEch)
        assertFalse(raceRes.configUpdated)
        assertFalse(raceRes.needEngineRotate)
        assertEquals(CronetEchConfigStore.SOURCE_QUIC_RETRY, raceRes.source)
        assertEquals(0, saveCount)
        assertFalse(coordinator.wasRecentlyRefreshed())

        // 4. System DNS fallback returning identical bytes
        raceMode = "fail"
        clock += 1000L
        wallClock += 1000L
        val dnsRes = coordinator.refreshEchConfig("104.18.42.239", force = true)
        assertTrue(dnsRes.canUseEch)
        assertFalse(dnsRes.configUpdated)
        assertFalse(dnsRes.needEngineRotate)
        assertEquals(CronetEchConfigStore.SOURCE_QUIC_RETRY, dnsRes.source)
        assertEquals(0, saveCount)
        assertFalse(coordinator.wasRecentlyRefreshed())
        assertEquals(100L, coordinator.getConfigSnapshot().updatedAtMs)

        coordinator.fallbackToPlainQuic()
        val manualWhileFallback = coordinator.applyManualConfig(baseConfig.copyOf())
        assertTrue(manualWhileFallback.applied)
        assertFalse(manualWhileFallback.updated)
        assertFalse(manualWhileFallback.needEngineRotate)
        assertTrue(coordinator.getConfigSnapshot().fallbackPlainQuic)

        val dnsWhileFallback = coordinator.refreshEchConfig("104.18.42.239", force = true)
        assertFalse(dnsWhileFallback.canUseEch)
        assertTrue(dnsWhileFallback.fallbackPlainQuic)
        assertFalse(dnsWhileFallback.configUpdated)
        assertFalse(dnsWhileFallback.needEngineRotate)
        assertFalse(native.lastQuicEnabled)
        assertEquals(0, saveCount)
        assertEquals(100L, coordinator.getConfigSnapshot().updatedAtMs)
    }

    @Test
    fun `unchanged refresh verification arms fuse for subsequent QUIC ECH rejections`() {
        val native = FakeNativeBridge()
        val baseConfig = makeEchConfigList(0x52.toByte())
        val persistence = object : CronetEchConfigStore.Persistence {
            var stored: CronetEchConfigStore.StoredEchConfig? =
                CronetEchConfigStore.StoredEchConfig(baseConfig.copyOf(), CronetEchConfigStore.SOURCE_QUIC_RETRY, 100L)

            override fun load(): CronetEchConfigStore.StoredEchConfig? = stored
            override fun save(bytes: ByteArray, source: String, updatedAtMs: Long) {
                stored = CronetEchConfigStore.StoredEchConfig(bytes.copyOf(), source, updatedAtMs)
            }
            override fun clear() {
                stored = null
            }
        }
        var mode = "tcp_accepted"
        var clock = 1000L

        val coordinator = CronetEchCoordinator(
            nativeBridge = native,
            persistence = persistence,
            tcpExchangeRunner = object : CronetEchCoordinator.TcpExchangeRunner {
                override fun runExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): CronetEchCoordinator.TcpExchangeOutcome = when (mode) {
                    "tcp_accepted" -> {
                        native.snapshot = native.snapshot.copy(
                            tcpAcceptedCount = native.snapshot.tcpAcceptedCount + 1L,
                        )
                        CronetEchCoordinator.TcpExchangeOutcome(200, "h2", null)
                    }
                    else -> CronetEchCoordinator.TcpExchangeOutcome(null, null, "failed")
                }

                override fun runQuicExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): CronetEchCoordinator.TcpExchangeOutcome =
                    CronetEchCoordinator.TcpExchangeOutcome(null, null, "failed")
            },
            systemDnsFallback = object : CronetEchCoordinator.SystemDnsFallback {
                override fun queryEchConfig(timeoutMs: Long, cancelCheck: () -> Boolean): ByteArray? =
                    baseConfig.copyOf()
            },
            tryEchEnabledProvider = { true },
            directConnectEnabledProvider = { true },
            clockMs = { clock },
        )

        // 1. TCP accepts current non-seed config: not treated as updated, but subsequent QUIC rejection must fuse.
        native.snapshot = native.snapshot.copy(quicRejectedCount = 1L)
        val tcpConfirm = coordinator.refreshEchConfig("104.18.42.239", force = true)
        assertTrue(tcpConfirm.canUseEch)
        assertFalse(tcpConfirm.configUpdated)
        assertFalse(coordinator.wasRecentlyRefreshed())
        assertNull(coordinator.tryFuseAfterRecentRefresh())

        native.snapshot = native.snapshot.copy(quicRejectedCount = 2L)
        val firstGen = coordinator.tryFuseAfterRecentRefresh()
        assertNotNull(firstGen)
        assertEquals(firstGen, coordinator.currentFallbackGeneration())
        assertTrue(coordinator.getStatusSummary().fallbackPlainQuic)
        assertFalse(native.lastQuicEnabled)

        // 2. After network reset, DNS returning identical bytes also arms fuse for subsequent QUIC rejections.
        coordinator.onNetworkChanged()
        assertNull(coordinator.currentFallbackGeneration())
        mode = "dns_same"
        clock += 20_000L
        val dnsConfirm = coordinator.refreshEchConfig("104.18.42.239", force = true)
        assertTrue(dnsConfirm.canUseEch)
        assertFalse(dnsConfirm.configUpdated)
        assertFalse(coordinator.wasRecentlyRefreshed())
        assertNull(coordinator.tryFuseAfterRecentRefresh())

        native.snapshot = native.snapshot.copy(quicRejectedCount = 3L)
        val secondGen = coordinator.tryFuseAfterRecentRefresh()
        assertNotNull(secondGen)
        assertTrue(secondGen!! > firstGen!!)
        assertEquals(secondGen, coordinator.currentFallbackGeneration())
        assertTrue(coordinator.getStatusSummary().fallbackPlainQuic)
    }

    @Test
    fun `tryFuseAfterRecentRefresh does not falsely fuse while acceptNewConfig is persisting new config`() {
        val native = FakeNativeBridge()
        val freshConfig = makeEchConfigList(0x61.toByte())
        lateinit var coordinator: CronetEchCoordinator
        var fuseResultDuringSave: Long? = -1L

        val persistence = object : CronetEchConfigStore.Persistence {
            var stored: CronetEchConfigStore.StoredEchConfig? = null

            override fun load(): CronetEchConfigStore.StoredEchConfig? = stored
            override fun save(bytes: ByteArray, source: String, updatedAtMs: Long) {
                // Simulate concurrent stale rejection checking tryFuseAfterRecentRefresh before syncNativeConfig finishes.
                fuseResultDuringSave = coordinator.tryFuseAfterRecentRefresh()
                stored = CronetEchConfigStore.StoredEchConfig(bytes.copyOf(), source, updatedAtMs)
            }
            override fun clear() {
                stored = null
            }
        }

        coordinator = CronetEchCoordinator(
            nativeBridge = native,
            persistence = persistence,
            tcpExchangeRunner = object : CronetEchCoordinator.TcpExchangeRunner {
                override fun runExchange(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelCheck: () -> Boolean,
                ): CronetEchCoordinator.TcpExchangeOutcome =
                    CronetEchCoordinator.TcpExchangeOutcome(null, null, "unused")
            },
            systemDnsFallback = object : CronetEchCoordinator.SystemDnsFallback {
                override fun queryEchConfig(timeoutMs: Long, cancelCheck: () -> Boolean): ByteArray? =
                    freshConfig.copyOf()
            },
            tryEchEnabledProvider = { true },
            directConnectEnabledProvider = { true },
            clockMs = { 1000L },
        )

        native.snapshot = native.snapshot.copy(quicRejectedCount = 1L)
        val res = coordinator.refreshEchConfig("104.18.42.239", force = true)
        assertTrue(res.canUseEch)
        assertTrue(res.configUpdated)
        assertNull("Concurrent stale rejection during persistence.save must not fuse new config", fuseResultDuringSave)
        assertFalse(coordinator.getStatusSummary().fallbackPlainQuic)
        assertTrue(native.lastQuicEnabled)
    }
}
