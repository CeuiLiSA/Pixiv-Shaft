package ceui.lisa.http

import android.content.Context
import android.os.SystemClock
import ceui.lisa.activities.Shaft
import ceui.lisa.utils.Params
import com.tencent.mmkv.MMKV
import java.io.File
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.Collections
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.chromium.net.CronetEngine
import org.chromium.net.CronetException
import org.chromium.net.NetworkException
import org.chromium.net.UrlRequest
import org.chromium.net.UrlResponseInfo
import timber.log.Timber

/**
 * 直连 Cronet 引擎的域名规则单一事实源、多边缘 IP 候选池与自动探活容灾调度器。
 *
 * 解决两个现网问题：
 * 1. 所有受直连保护的 Pixiv / FANBOX 域名统一从 [DIRECT_CONNECT_HOST_LIST] 生成
 *    `HostResolverRules` 与 `QuicHint`，避免 allowlist 与映射规则漂移。
 * 2. 不再把直连绑死在单个 Cloudflare IP 上：保留多网段 Anycast 候选（并按需吸收 DoH
 *    结果），在连续传输失败或网络诊断时并发探活，快速切换到可用边缘节点，同时通过引用计数
 *    与独立存储目录避免切换期间触发 Cronet 的 storage path 占用冲突或提前 shutdown。
 */
internal class CronetEdgeRouter(
    private val engineFactory: EngineFactory,
    private val edgeProbe: EdgeProbe,
    private val dohIpProvider: DohIpProvider,
    private val preferredIpStore: PreferredIpStore,
    private val storageAllocator: StorageAllocator,
    private val defaultCandidates: List<String> = DEFAULT_EDGE_IPS,
    private val failureThreshold: Int = DEFAULT_FAILURE_THRESHOLD,
    private val switchCooldownMs: Long = DEFAULT_SWITCH_COOLDOWN_MS,
    private val allFailedCooldownMs: Long = DEFAULT_ALL_FAILED_COOLDOWN_MS,
    private val probeTotalTimeoutMs: Long = DEFAULT_PROBE_TOTAL_TIMEOUT_MS,
    private val perProbeTimeoutMs: Long = DEFAULT_PER_PROBE_TIMEOUT_MS,
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val probeExecutor: ExecutorService = defaultProbeExecutor,
    private val shutdownExecutor: ExecutorService = defaultShutdownExecutor,
    private val dohEnabledProvider: () -> Boolean = {
        Shaft.sSettings != null && Shaft.sSettings.isUseSecureDns
    },
    private val userPreferredIpProvider: () -> String? = {
        CfPreferredEdgeStore.activeIpv4OrNull()
    },
    private val echCoordinator: CronetEchCoordinator? = null,
    private val echEngineRotateExecutor: ExecutorService = defaultEchEngineRotateExecutor,
    val alpnMode: CronetAlpnMode = CronetAlpnMode.AUTO,
    private val discoveredIpProvider: () -> String? = { null },
    imageRouterFactory: (() -> CronetEdgeRouter)? = null,
    val isImageLoadingRouter: Boolean = false,
    private val imageProtocolEngineFactory: ((String, File?, CronetAlpnMode) -> CronetEngine)? = null,
    private val imageRecordProvider: () -> CfDiscoveredEdges = { CfDiscoveredEdges.load() },
    private val onRestrictedEdgeEvicted: (String) -> Unit = {},
) {
    private val imageRouter = lazy { imageRouterFactory?.invoke() }

    fun imageLoadingRouter(): CronetEdgeRouter = checkNotNull(imageRouter.value)

    fun initializedImageRouter(): CronetEdgeRouter? =
        if (imageRouter.isInitialized()) imageRouter.value else null

    interface EngineFactory {
        @Throws(UnsatisfiedLinkError::class)
        fun create(edgeIp: String, storageDir: File?): CronetEngine
    }

    interface EdgeProbe {
        fun probe(edgeIp: String, timeoutMs: Long, cancelSignal: AtomicBoolean): ProbeAttempt
    }

    interface DohIpProvider {
        /** 零耗时读取已缓存的 DoH 公网 IPv4（不发网络请求）。 */
        fun getCachedCandidateIps(): List<String> = emptyList()

        /** 兜底实时拉取 DoH 候选 IP（仅在首轮内置 + 缓存候选全挂时触发）。 */
        fun fetchCandidateIps(timeoutMs: Long, cancelCheck: () -> Boolean = { false }): List<String>
    }

    interface PreferredIpStore {
        fun load(): String?
        fun save(ip: String)
        fun clearIfMatches(ip: String) = Unit
    }

    interface StorageAllocator {
        fun allocate(): File?
        fun release(dir: File?)
    }

    data class ProbeAttempt(
        val ip: String,
        val httpCode: Int?,
        val protocol: String?,
        val elapsedMs: Long,
        val error: String? = null,
        val traceResponseHeaders: String? = null,
        val reachedOrigin: Boolean = false,
        val edgeIpRestricted: Boolean = false,
    ) {
        /**
         * 分级评分，数值越小越优：
         * - 1: HTTP 200 且协商为 QUIC/HTTP3（目标直连路径全通）
         * - 2: HTTP 200（其他协议，如代理/无阻断环境下的 H2/H1.1）
         * - 3: 非 200 但拿到有效 HTTP 响应（如 403/429，说明边缘节点传输层可达；排除 CF Error 1034 受限节点）
         * - null: 传输失败或边缘受限（Error 1034），不可用
         */
        val tier: Int?
            get() = when {
                edgeIpRestricted -> null
                httpCode == 200 && isQuicProtocol(protocol) -> 1
                httpCode == 200 -> 2
                httpCode != null && httpCode in 201..499 -> 3
                else -> null
            }

        val isReachable: Boolean get() = tier != null
        val isBestQuicOk: Boolean get() = tier == 1
    }

    data class ProbeOutcome(
        val previousIp: String,
        val selectedIp: String?,
        val switched: Boolean,
        val selectedAttempt: ProbeAttempt?,
        val attempts: List<ProbeAttempt>,
        val engineUnavailable: Boolean = false,
        val skippedByCooldown: Boolean = false,
    )

    data class FailoverOutcome(
        val shouldRetryIdempotent: Boolean,
        val activeIp: String,
        val probeOutcome: ProbeOutcome? = null,
        val echRecovered: Boolean = false,
    )

    /**
     * 带引用计数的活跃 CronetEngine 句柄：
     * 切换新边缘节点后旧引擎不会立刻 shutdown，而是等所有在途请求 [release] 归零后
     * 在独立的 [shutdownExecutor] 线程中关闭并归还存储目录。
     */
    inner class ManagedEngine(
        val edgeIp: String,
        val engine: CronetEngine,
        private val storageDir: File?,
    ) {
        private val stateLock = Any()
        private var inFlight = 0
        private var retired = false
        private var shutdownScheduled = false

        fun tryAcquire(): Boolean = synchronized(stateLock) {
            if (retired) {
                false
            } else {
                inFlight++
                busyHandles.incrementAndGet()
                true
            }
        }

        fun release() {
            val shouldShutdown = synchronized(stateLock) {
                if (inFlight > 0) {
                    inFlight--
                    busyHandles.decrementAndGet()
                }
                if (retired && inFlight == 0 && !shutdownScheduled) {
                    shutdownScheduled = true
                    true
                } else {
                    false
                }
            }
            if (shouldShutdown) {
                scheduleShutdown()
            }
        }

        fun retire() {
            val shouldShutdown = synchronized(stateLock) {
                retired = true
                if (inFlight == 0 && !shutdownScheduled) {
                    shutdownScheduled = true
                    true
                } else {
                    false
                }
            }
            if (shouldShutdown) {
                scheduleShutdown()
            }
        }

        private fun scheduleShutdown() {
            shutdownExecutor.execute {
                try {
                    engine.shutdown()
                } catch (t: Throwable) {
                    Timber.tag(TAG).w("Shutdown retired CronetEngine(%s) failed: %s", edgeIp, t.message)
                } finally {
                    storageAllocator.release(storageDir)
                }
            }
        }
    }

    private val lock = Any()
    private val imageEngines = LinkedHashMap<Pair<String, CronetAlpnMode>, ManagedEngine>(6, 0.75f, true)
    private val restrictedEdgeIps = ConcurrentHashMap.newKeySet<String>()
    private val busyHandles = AtomicInteger()
    private val echEngineRotatePending = AtomicBoolean(false)

    @Volatile
    private var engineUnavailable = false
    private var activeEngine: ManagedEngine? = null

    @Volatile
    private var activeEdgeIp: String = resolveInitialEdgeIp()
    private var consecutiveFailures = 0
    private var lastSwitchAtMs = Long.MIN_VALUE
    private var lastAllFailedAtMs = Long.MIN_VALUE
    private var lastEchEngineRotateAtMs = Long.MIN_VALUE
    private var lastFallbackRotationGeneration = 0L
    private var inFlightProbe: CompletableFuture<ProbeOutcome>? = null

    private fun resolveInitialEdgeIp(): String {
        val userPreferred = runCatching { userPreferredIpProvider() }.getOrNull()
        if (userPreferred != null && isValidPublicIpv4(userPreferred)) {
            return userPreferred
        }
        return resolveFallbackEdgeIp()
    }

    private fun resolveFallbackEdgeIp(): String {
        val discovered = runCatching { discoveredIpProvider() }.getOrNull()
        if (discovered != null && isValidPublicIpv4(discovered) && discovered !in restrictedEdgeIps) {
            return discovered
        }
        val persisted = runCatching { preferredIpStore.load() }.getOrNull()
        if (persisted != null && isValidPublicIpv4(persisted) && persisted !in restrictedEdgeIps) {
            return persisted
        }
        return defaultCandidates.firstOrNull { isValidIpv4Syntax(it) && it !in restrictedEdgeIps }
            ?: defaultCandidates.firstOrNull { isValidIpv4Syntax(it) }
            ?: CronetInterceptor.CF_IP_PRIMARY
    }

    fun isUnavailable(): Boolean = engineUnavailable

    fun hasActiveRequests(): Boolean = busyHandles.get() != 0 || synchronized(lock) { inFlightProbe != null }

    internal fun closeMeasurementEngine() = synchronized(lock) {
        engineUnavailable = true
        activeEngine?.retire()
        activeEngine = null
    }

    fun getActiveEdgeIp(): String = activeEdgeIp

    /** 网络切换（如 Wi-Fi ↔ 蜂窝）后清空冷却期与受限边缘黑名单，允许新网络下立刻探活。 */
    fun onNetworkChanged() {
        restrictedEdgeIps.clear()
        synchronized(lock) {
            consecutiveFailures = 0
            lastAllFailedAtMs = Long.MIN_VALUE
            lastSwitchAtMs = Long.MIN_VALUE
            lastEchEngineRotateAtMs = Long.MIN_VALUE
        }
        echCoordinator?.onNetworkChanged()
    }

    /** 设置页切换「尝试 ECH」开关后在独立单线程执行原生同步与引擎重建，避免阻塞主线程。 */
    fun onTryEchChanged() {
        try {
            echEngineRotateExecutor.execute {
                echCoordinator?.onTryEchSettingChanged()
                synchronized(lock) {
                    consecutiveFailures = 0
                    lastAllFailedAtMs = Long.MIN_VALUE
                    lastSwitchAtMs = Long.MIN_VALUE
                    imageEngines.values.forEach { it.retire() }
                    imageEngines.clear()
                    if (activeEngine != null && !engineUnavailable) {
                        recreateActiveEngineLocked()
                    }
                }
            }
        } catch (t: Throwable) {
            Timber.tag(TAG).w(t, "Failed to schedule CronetEngine update after tryEch change")
        }
    }

    fun snapshotQuicEchRejectedCount(): Long = echCoordinator?.snapshotQuicRejectedCount() ?: 0L

    fun getEchStatusSummary(): CronetEchCoordinator.StatusSummary? = echCoordinator?.getStatusSummary()

    fun getEchConfigSnapshot(): CronetEchCoordinator.ConfigSnapshot? = echCoordinator?.getConfigSnapshot()

    fun applyEchConfig(
        bytes: ByteArray,
        source: String = CronetEchConfigStore.SOURCE_MANUAL_IMPORT,
    ): CronetEchCoordinator.ApplyConfigResult? {
        val res = echCoordinator?.applyManualConfig(bytes, source) ?: return null
        if (res.needEngineRotate) {
            rotateEnginesForEchUpdate()
            initializedImageRouter()?.rotateEnginesForEchUpdate()
        }
        return res
    }

    fun resetEchConfigToSeed(): CronetEchCoordinator.ApplyConfigResult? {
        val res = echCoordinator?.resetToSeedConfig() ?: return null
        if (res.needEngineRotate) {
            rotateEnginesForEchUpdate()
            initializedImageRouter()?.rotateEnginesForEchUpdate()
        }
        return res
    }

    fun testEchTcpExchange(
        forceRetryProbe: Boolean = false,
        cancelCheck: () -> Boolean = { false },
    ): CronetEchCoordinator.TcpExchangeTestResult? =
        runEchExchangeTest(useQuic = false, forceRetryProbe = forceRetryProbe, cancelCheck = cancelCheck)

    fun testEchQuicExchange(
        forceRetryProbe: Boolean = false,
        cancelCheck: () -> Boolean = { false },
    ): CronetEchCoordinator.TcpExchangeTestResult? =
        runEchExchangeTest(useQuic = true, forceRetryProbe = forceRetryProbe, cancelCheck = cancelCheck)

    private fun runEchExchangeTest(
        useQuic: Boolean,
        forceRetryProbe: Boolean,
        cancelCheck: () -> Boolean,
    ): CronetEchCoordinator.TcpExchangeTestResult? {
        val coordinator = echCoordinator ?: return null
        val edgeIp = activeEdgeIp
        val res = if (useQuic) {
            coordinator.testQuicExchange(
                edgeIp = edgeIp,
                forceRetryProbe = forceRetryProbe,
                applyRetryResult = !forceRetryProbe,
                cancelCheck = cancelCheck,
            )
        } else {
            coordinator.testTcpExchange(
                edgeIp = edgeIp,
                forceRetryProbe = forceRetryProbe,
                applyRetryResult = !forceRetryProbe,
                cancelCheck = cancelCheck,
            )
        }
        if (res.appliedToRuntime && coordinator.isTryEchEnabled() && coordinator.isDirectConnectEnabled()) {
            rotateEnginesForEchUpdate()
            initializedImageRouter()?.rotateEnginesForEchUpdate()
        }
        return res
    }

    private fun rotateEnginesForEchUpdate() {
        synchronized(lock) {
            imageEngines.values.forEach { it.retire() }
            imageEngines.clear()
            if (activeEngine != null && !engineUnavailable) {
                recreateActiveEngineLocked()
            }
        }
    }

    /** 用户优选 CF 域名/IP 变更或冷启动失效时同步更新当前活跃边缘 IP。 */
    fun syncUserPreferredEdge() {
        synchronized(lock) {
            val userPreferred = runCatching { userPreferredIpProvider() }.getOrNull()
                ?.takeIf { isValidPublicIpv4(it) }
            val targetIp = userPreferred ?: resolveFallbackEdgeIp()
            consecutiveFailures = 0
            lastAllFailedAtMs = Long.MIN_VALUE
            lastSwitchAtMs = Long.MIN_VALUE
            inFlightProbe?.cancel(false)
            inFlightProbe = null
            if (isImageLoadingRouter && imageEngines.isNotEmpty()) {
                val keepIps = if (userPreferred != null) {
                    emptySet()
                } else {
                    CfDiscoveredEdges.load().imageIps.toSet()
                }
                val iterator = imageEngines.entries.iterator()
                while (iterator.hasNext()) {
                    val entry = iterator.next()
                    if (entry.key.first !in keepIps) {
                        entry.value.retire()
                        iterator.remove()
                    }
                }
            }
            if (activeEdgeIp == targetIp) return
            if (activeEngine == null) {
                activeEdgeIp = targetIp
            } else {
                switchActiveEngineLocked(targetIp, persist = false)
            }
        }
    }

    private val imageHeaderBackoff = ImageHeaderBackoff(clockMs)

    @JvmOverloads
    fun selectImageEdge(imageUrl: String, avoidCooledImageEdges: Boolean = false): String? {
        if (!isImageLoadingRouter || CfPreferredEdgeStore.DefaultBackend.loadConfigured().isNotBlank()) return null
        val record = imageRecordProvider()
        if (record.imageIp != activeEdgeIp || record.imageAlternates.isEmpty()) return null
        val ips = record.activeImageIps.filterNot { it in restrictedEdgeIps }
        if (ips.isEmpty()) return null
        val selected = imageEdgeForUrl(imageUrl, ips)
        val target = if (avoidCooledImageEdges && imageHeaderBackoff.isCooling(selected)) {
            ips.firstOrNull { !imageHeaderBackoff.isCooling(it) } ?: selected
        } else {
            selected
        }
        return target.takeUnless { it == activeEdgeIp }
    }

    fun allowsImageHeaderFailover(): Boolean =
        isImageLoadingRouter && CfPreferredEdgeStore.DefaultBackend.loadConfigured().isBlank()

    fun alternateImageHeaderEdge(currentIp: String): String? {
        if (!allowsImageHeaderFailover()) return null
        val record = imageRecordProvider()
        if (record.imageIp != activeEdgeIp) return null
        return record.activeImageIps.firstOrNull {
            it != currentIp && it !in restrictedEdgeIps && !imageHeaderBackoff.isCooling(it)
        }
    }

    fun onImageHeaderTimeout(ip: String) {
        if (imageHeaderBackoff.timedOut(ip)) {
            Timber.tag(TAG).i("Image edge %s cooled after consecutive response-header timeouts", ip)
        }
    }

    fun onImageHeadersReceived(ip: String) {
        imageHeaderBackoff.receivedHeaders(ip)
    }

    fun selectImageRecovery(
        currentIp: String,
        protocol: okhttp3.Protocol,
        excludeIps: Set<String> = emptySet(),
    ): CronetInterceptor.ImageEdgeAffinity? {
        if (!isImageLoadingRouter) return null
        if (CfPreferredEdgeStore.DefaultBackend.loadConfigured().isNotBlank()) {
            Timber.tag("PixivImageRanges").i("original edge jump unavailable reason=preferred-edge")
            return null
        }
        val record = CfDiscoveredEdges.load()
        val candidates = record.recoveryImageIps(currentIp).filterNot { it in restrictedEdgeIps }
        if (candidates.isEmpty()) {
            Timber.tag("PixivImageRanges").i(
                "original edge jump unavailable reason=no-candidate current=%s recorded=%s",
                currentIp,
                record.imageIps,
            )
            return null
        }
        val ip = candidates.firstOrNull { it !in excludeIps } ?: candidates.first()
        return CronetInterceptor.ImageEdgeAffinity(ip, recoveryMode(protocol))
    }

    private fun recoveryMode(protocol: okhttp3.Protocol): CronetAlpnMode {
        if (alpnMode != CronetAlpnMode.AUTO) return alpnMode
        // 没有 ECH 时明文 TCP 路径大概率被中间人 RST，只在 QUIC 上硬换 IP。
        if (echCoordinator?.isQuicEchActive() != true) return CronetAlpnMode.H3
        return when (protocol) {
            okhttp3.Protocol.QUIC -> CronetAlpnMode.HTTP_1_1
            okhttp3.Protocol.HTTP_1_1 -> CronetAlpnMode.H2
            else -> CronetAlpnMode.H3
        }
    }

    @JvmOverloads
    fun acquireImageEngine(ip: String, mode: CronetAlpnMode = alpnMode): ManagedEngine? = synchronized(lock) {
        if (!isValidPublicIpv4(ip) || engineUnavailable) return null
        if (mode != alpnMode && (alpnMode != CronetAlpnMode.AUTO || imageProtocolEngineFactory == null)) return null
        if (ip == activeEdgeIp && mode == alpnMode) return acquireActiveEngine()
        val key = ip to mode
        imageEngines[key]?.let { if (it.tryAcquire()) return it }
        val engine = createManagedEngineLocked(ip, mode) ?: return null
        imageEngines[key] = engine
        if (imageEngines.size > 5) {
            val oldest = imageEngines.entries.iterator()
            oldest.next().value.retire()
            oldest.remove()
        }
        engine.takeIf { it.tryAcquire() }
    }

    /** 仅用于测试或诊断，强制把当前活跃引擎切到指定 IP（允许 TEST-NET IP 模拟黑洞故障）。 */
    fun forceEdgeIpForTest(edgeIp: String): Boolean {
        require(isValidIpv4Syntax(edgeIp)) { "Invalid IPv4 syntax: $edgeIp" }
        synchronized(lock) {
            lastAllFailedAtMs = Long.MIN_VALUE
            lastSwitchAtMs = Long.MIN_VALUE
            consecutiveFailures = 0
            return switchActiveEngineLocked(edgeIp, persist = false)
        }
    }

    fun acquireActiveEngine(): ManagedEngine? {
        if (engineUnavailable) return null
        while (true) {
            val current = synchronized(lock) {
                if (engineUnavailable) return null
                activeEngine
            }
            if (current != null && current.tryAcquire()) {
                return current
            }
            val acquired = synchronized(lock) {
                if (engineUnavailable) return null
                val existing = activeEngine
                if (existing != null && existing.tryAcquire()) {
                    return existing
                }
                val created = createAndInstallEngineLocked(activeEdgeIp) ?: return null
                if (created.tryAcquire()) created else null
            }
            if (acquired != null) {
                return acquired
            }
        }
    }

    private fun createManagedEngineLocked(edgeIp: String, mode: CronetAlpnMode = alpnMode): ManagedEngine? {
        val storageDir = storageAllocator.allocate()
        val engine = try {
            if (mode == alpnMode) {
                engineFactory.create(edgeIp, storageDir)
            } else {
                checkNotNull(imageProtocolEngineFactory).invoke(edgeIp, storageDir, mode)
            }
        } catch (e: UnsatisfiedLinkError) {
            storageAllocator.release(storageDir)
            engineUnavailable = true
            Timber.tag(TAG).e(e, "Cronet native library unavailable, direct connect disabled")
            return null
        } catch (t: Throwable) {
            storageAllocator.release(storageDir)
            throw t
        }
        echCoordinator?.onEngineBuilt()
        return ManagedEngine(edgeIp, engine, storageDir)
    }

    private fun createAndInstallEngineLocked(edgeIp: String): ManagedEngine? {
        val managed = createManagedEngineLocked(edgeIp) ?: return null
        imageEngines.remove(edgeIp to alpnMode)?.retire()
        val previous = activeEngine
        activeEngine = managed
        activeEdgeIp = edgeIp
        previous?.retire()
        return managed
    }

    private fun recreateActiveEngineLocked(): Boolean {
        if (engineUnavailable) return false
        return try {
            val recreated = createAndInstallEngineLocked(activeEdgeIp) != null
            if (recreated) {
                Timber.tag(TAG).i("Recreated CronetEngine(%s) after ECH config update", activeEdgeIp)
            }
            recreated
        } catch (t: Throwable) {
            Timber.tag(TAG).e(t, "Failed to recreate CronetEngine(%s) after ECH update", activeEdgeIp)
            false
        }
    }

    private fun switchActiveEngineLocked(newIp: String, persist: Boolean): Boolean {
        if (engineUnavailable) return false
        val current = activeEngine
        if (current != null && current.edgeIp == newIp) {
            activeEdgeIp = newIp
            if (persist && isValidPublicIpv4(newIp)) {
                runCatching { preferredIpStore.save(newIp) }
            }
            return true
        }
        val created = try {
            createAndInstallEngineLocked(newIp)
        } catch (t: Throwable) {
            Timber.tag(TAG).e(t, "Failed to switch CronetEngine to %s", newIp)
            return false
        }
        if (created == null) return false
        if (persist && isValidPublicIpv4(newIp)) {
            runCatching { preferredIpStore.save(newIp) }
        }
        return true
    }

    fun onRequestSucceeded(edgeIp: String, usedTcp: Boolean) {
        val onActiveEdge = synchronized(lock) {
            if (activeEdgeIp != edgeIp) {
                false
            } else {
                consecutiveFailures = 0
                true
            }
        }
        if (onActiveEdge && usedTcp && echCoordinator?.applyPendingRetryConfig() == true) {
            scheduleEchEngineRotate()
        }
    }

    /**
     * TCP 回退成功后已拿到新的 ECH 配置，原生层配置也已热同步；引擎重建放到独立线程，
     * 避免在业务请求线程上持锁创建 CronetEngine 阻塞后续并发请求。
     */
    private fun scheduleEchEngineRotate() {
        if (!echEngineRotatePending.compareAndSet(false, true)) return
        try {
            echEngineRotateExecutor.execute {
                echEngineRotatePending.set(false)
                rotateEnginesForEchUpdate()
                initializedImageRouter()?.rotateEnginesForEchUpdate()
            }
        } catch (t: Throwable) {
            echEngineRotatePending.set(false)
            Timber.tag(TAG).w(t, "Failed to schedule CronetEngine rotation after ECH config update")
        }
    }

    /**
     * 收到 Cloudflare Error 1034（Edge IP Restricted）时立即淘汰该边缘 IP：
     * 1. 加入当前网络受限黑名单，避免后续探活或回退再次选回；
     * 2. 清除已持久化的自动发现/优选缓存记录，避免被 3 小时有效期钉死；
     * 3. 退役对应缓存引擎并立即切离到健康边缘节点（不等待连续失败阈值或切换冷却期）。
     */
    @JvmOverloads
    fun onEdgeIpRestricted(
        restrictedIp: String,
        cancelCheck: () -> Boolean = { false },
    ): FailoverOutcome {
        if (engineUnavailable || failureThreshold == Int.MAX_VALUE) {
            return FailoverOutcome(shouldRetryIdempotent = false, activeIp = activeEdgeIp)
        }
        val userLocked = runCatching { userPreferredIpProvider() }.getOrNull()
        if (userLocked != null && userLocked == restrictedIp) {
            return FailoverOutcome(shouldRetryIdempotent = false, activeIp = activeEdgeIp)
        }

        restrictedEdgeIps.add(restrictedIp)
        runCatching { onRestrictedEdgeEvicted(restrictedIp) }
        runCatching { preferredIpStore.clearIfMatches(restrictedIp) }

        val joinFuture: CompletableFuture<ProbeOutcome>?
        val isLeader: Boolean
        synchronized(lock) {
            val iterator = imageEngines.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (entry.key.first == restrictedIp) {
                    entry.value.retire()
                    iterator.remove()
                }
            }
            if (activeEdgeIp != restrictedIp) {
                return FailoverOutcome(shouldRetryIdempotent = true, activeIp = activeEdgeIp)
            }
            val existing = inFlightProbe
            if (existing != null) {
                joinFuture = existing
                isLeader = false
            } else {
                val future = CompletableFuture<ProbeOutcome>()
                inFlightProbe = future
                joinFuture = future
                isLeader = true
            }
        }

        val outcome = if (isLeader) {
            executeProbeAsLeader(joinFuture!!, restrictedIp, force = true, cancelCheck = cancelCheck)
        } else {
            awaitProbeFuture(joinFuture!!, cancelCheck)
        }

        // 若探活未选出新节点（瞬时抖动或当前请求中途被取消），仍必须立刻脱离已确认 1034 的边缘 IP：
        // 未取消时同步切至兜底引擎以便本请求直接重试；已取消时 O(1) 退役坏引擎并重置活跃 IP，
        // 避免后续新请求再次撞上同一个 1034 节点。
        if (activeEdgeIp == restrictedIp) {
            synchronized(lock) {
                if (activeEdgeIp == restrictedIp) {
                    val fallback = defaultCandidates.firstOrNull {
                        isValidPublicIpv4(it) && it !in restrictedEdgeIps
                    }
                    if (fallback != null) {
                        if (cancelCheck()) {
                            activeEngine?.retire()
                            activeEngine = null
                            activeEdgeIp = fallback
                        } else {
                            switchActiveEngineLocked(fallback, persist = false)
                        }
                    }
                }
            }
        }

        val currentIp = activeEdgeIp
        val switchedAway = currentIp != restrictedIp
        Timber.tag(TAG).w(
            "Evicted CF Error 1034 edge %s -> %s (switched=%s, image=%s)",
            restrictedIp,
            currentIp,
            switchedAway,
            isImageLoadingRouter,
        )
        return FailoverOutcome(
            shouldRetryIdempotent = switchedAway,
            activeIp = currentIp,
            probeOutcome = outcome,
        )
    }

    /**
     * 上报一次传输层失败（调用方已排除主动取消、设备断网和业务 HTTP 响应）。
     * 达到连续失败阈值且不在冷却期时，执行 single-flight 并发探活并尝试切换边缘节点。
     */
    fun onTransportFailure(
        failedIp: String,
        cancelCheck: () -> Boolean = { false },
    ): FailoverOutcome = onTransportFailureWithEch(
        failedIp = failedIp,
        observedQuicEchRejected = false,
        cancelCheck = cancelCheck,
    )

    @JvmOverloads
    fun onTransportFailureWithEch(
        failedIp: String,
        observedQuicEchRejected: Boolean,
        cancelCheck: () -> Boolean = { false },
    ): FailoverOutcome {
        if (engineUnavailable) {
            return FailoverOutcome(shouldRetryIdempotent = false, activeIp = activeEdgeIp)
        }
        if (echCoordinator != null && echCoordinator.isTryEchEnabled()) {
            if (observedQuicEchRejected) {
                return handleQuicEchFailure(failedIp, cancelCheck)
            }
            // 若并发请求已把活跃边缘切到新节点，直接按新节点重试。
            val currentIpAfterSwitch = synchronized(lock) { activeEdgeIp }
            if (currentIpAfterSwitch != failedIp) {
                return FailoverOutcome(shouldRetryIdempotent = true, activeIp = currentIpAfterSwitch)
            }
            // 未观察到 QUIC ECH 拒绝计数变化时，仅零成本检查是否已有捕获的 retry_configs
            // （覆盖竞态漏看拒绝计数的场景），不再因普通传输失败主动起双临时引擎探测；
            // 若确实需要刷新 ECH 配置，会由边缘容灾首轮候选全挂后的兜底分支统一触发。
            adoptPendingRetryOutcome(echCoordinator, failedIp)?.let { return it }
        }
        // 用户显式锁定了有效 CF 优选节点时，严格锁定该 IP，禁用自动容灾切换。
        val userLocked = runCatching { userPreferredIpProvider() }.getOrNull()
        if (userLocked != null && isValidPublicIpv4(userLocked)) {
            return FailoverOutcome(shouldRetryIdempotent = false, activeIp = activeEdgeIp)
        }

        val joinFuture: CompletableFuture<ProbeOutcome>?
        val isLeader: Boolean
        synchronized(lock) {
            // 另一条并发请求已经完成了边缘切换：当前调用方可以直接按新边缘重试一次。
            if (activeEdgeIp != failedIp) {
                return FailoverOutcome(shouldRetryIdempotent = true, activeIp = activeEdgeIp)
            }

            val existing = inFlightProbe
            if (existing != null) {
                joinFuture = existing
                isLeader = false
            } else {
                consecutiveFailures++
                if (consecutiveFailures < failureThreshold) {
                    return FailoverOutcome(shouldRetryIdempotent = false, activeIp = activeEdgeIp)
                }
                val now = clockMs()
                if (isInCooldownLocked(now)) {
                    return FailoverOutcome(shouldRetryIdempotent = false, activeIp = activeEdgeIp)
                }
                val future = CompletableFuture<ProbeOutcome>()
                inFlightProbe = future
                joinFuture = future
                isLeader = true
            }
        }

        val outcome = if (isLeader) {
            executeProbeAsLeader(joinFuture!!, failedIp, force = false, cancelCheck = cancelCheck)
        } else {
            awaitProbeFuture(joinFuture!!, cancelCheck)
        }

        val currentIp = activeEdgeIp
        val retry = outcome != null && (outcome.switched || currentIp != failedIp)
        return FailoverOutcome(
            shouldRetryIdempotent = retry,
            activeIp = currentIp,
            probeOutcome = outcome,
        )
    }

    /**
     * 主动探活并切换边缘节点（供网络诊断页或显式容灾调用）。
     * [force] 为 true 时跳过冷却期并优先探测当前边缘以外的候选节点。
     */
    fun probeAndSwitch(
        force: Boolean,
        cancelCheck: () -> Boolean = { false },
    ): ProbeOutcome {
        if (engineUnavailable) {
            return ProbeOutcome(
                previousIp = activeEdgeIp,
                selectedIp = null,
                switched = false,
                selectedAttempt = null,
                attempts = emptyList(),
                engineUnavailable = true,
            )
        }
        val userLocked = runCatching { userPreferredIpProvider() }.getOrNull()
        if (!force && userLocked != null && isValidPublicIpv4(userLocked)) {
            return ProbeOutcome(
                previousIp = activeEdgeIp,
                selectedIp = null,
                switched = false,
                selectedAttempt = null,
                attempts = emptyList(),
            )
        }

        val leaderFuture: CompletableFuture<ProbeOutcome>
        val isLeader: Boolean
        val currentIp: String
        synchronized(lock) {
            currentIp = activeEdgeIp
            val existing = inFlightProbe
            if (existing != null) {
                leaderFuture = existing
                isLeader = false
            } else {
                val now = clockMs()
                if (!force && isInCooldownLocked(now)) {
                    return ProbeOutcome(
                        previousIp = currentIp,
                        selectedIp = null,
                        switched = false,
                        selectedAttempt = null,
                        attempts = emptyList(),
                        skippedByCooldown = true,
                    )
                }
                val future = CompletableFuture<ProbeOutcome>()
                inFlightProbe = future
                leaderFuture = future
                isLeader = true
            }
        }

        return if (isLeader) {
            executeProbeAsLeader(leaderFuture, currentIp, force = force, cancelCheck = cancelCheck)
        } else {
            awaitProbeFuture(leaderFuture, cancelCheck) ?: ProbeOutcome(
                previousIp = currentIp,
                selectedIp = null,
                switched = false,
                selectedAttempt = null,
                attempts = emptyList(),
            )
        }
    }

    private fun adoptPendingRetryOutcome(
        coordinator: CronetEchCoordinator,
        failedIp: String,
    ): FailoverOutcome? = when (coordinator.adoptPendingRetryConfig()) {
        CronetEchCoordinator.PendingRetryAdoption.UPDATED -> {
            rotateActiveEngineAfterEchUpdate(failedIp, force = true)
            FailoverOutcome(
                shouldRetryIdempotent = true,
                activeIp = activeEdgeIp,
                echRecovered = true,
            )
        }
        CronetEchCoordinator.PendingRetryAdoption.SAME_AS_CURRENT -> {
            // 服务端 retry_configs 与当前配置一致：拒绝来自旧配置/旧引擎的残留握手，
            // 重建引擎清掉旧连接后继续用当前 ECH 配置重试（带短冷却，避免并发拒绝反复轮换）。
            // 若另一套共享 Coordinator 的 Router 已触发普通 QUIC 回退，仍按熔断代数给当前 Router 补轮换一次。
            val fallbackGeneration = coordinator.currentFallbackGeneration()
            if (fallbackGeneration != null) {
                rotateActiveEngineAfterEchUpdate(failedIp, fallbackGeneration = fallbackGeneration)
            } else {
                rotateActiveEngineAfterEchUpdate(failedIp)
            }
            FailoverOutcome(
                shouldRetryIdempotent = true,
                activeIp = activeEdgeIp,
                echRecovered = fallbackGeneration == null,
            )
        }
        CronetEchCoordinator.PendingRetryAdoption.NONE -> null
    }

    private fun handleQuicEchFailure(
        failedIp: String,
        cancelCheck: () -> Boolean,
    ): FailoverOutcome {
        val coordinator = echCoordinator ?: return FailoverOutcome(false, activeEdgeIp)
        adoptPendingRetryOutcome(coordinator, failedIp)?.let { return it }
        val fallbackGeneration = coordinator.tryFuseAfterRecentRefresh()
            ?: coordinator.currentFallbackGeneration()
        if (fallbackGeneration != null) {
            rotateActiveEngineAfterEchUpdate(failedIp, fallbackGeneration = fallbackGeneration)
            return FailoverOutcome(
                shouldRetryIdempotent = true,
                activeIp = activeEdgeIp,
                echRecovered = false,
            )
        }
        if (coordinator.hasRecentRefreshWindow()) {
            // 刚刷新/验证成功但本次拒绝来自刷新前旧引擎/旧握手的残留（并发请求可能已消费掉 pending 槽）：
            // 重建引擎用当前新配置重试即可（带短冷却，避免 15s 窗口内反复清空连接池或重复起双引擎竞速）。
            rotateActiveEngineAfterEchUpdate(failedIp, force = false)
            return FailoverOutcome(
                shouldRetryIdempotent = true,
                activeIp = activeEdgeIp,
                echRecovered = true,
            )
        }
        val refresh = coordinator.refreshEchConfig(failedIp, force = true, cancelCheck = cancelCheck)
        val refreshFallbackGeneration = refresh.fallbackGeneration
            ?: if (refresh.fallbackPlainQuic) coordinator.currentFallbackGeneration() else null
        if (refresh.needEngineRotate || refreshFallbackGeneration != null) {
            rotateActiveEngineAfterEchUpdate(
                failedIp,
                force = refresh.configUpdated,
                fallbackGeneration = refreshFallbackGeneration,
            )
        }
        return FailoverOutcome(
            shouldRetryIdempotent = refresh.canUseEch || refresh.fallbackPlainQuic,
            activeIp = activeEdgeIp,
            echRecovered = refresh.canUseEch,
        )
    }

    private fun rotateActiveEngineAfterEchUpdate(
        failedIp: String,
        force: Boolean = false,
        fallbackGeneration: Long? = null,
    ): Boolean = synchronized(lock) {
        if (fallbackGeneration != null) {
            // 单飞刷新会把同一个熔断结果交给多个请求，只有第一个请求需要轮换。
            if (fallbackGeneration <= lastFallbackRotationGeneration || activeEdgeIp != failedIp) {
                return@synchronized activeEngine != null
            }
        } else {
            val now = clockMs()
            if (!force &&
                lastEchEngineRotateAtMs != Long.MIN_VALUE &&
                now - lastEchEngineRotateAtMs < DEFAULT_ECH_ROTATE_COOLDOWN_MS
            ) {
                return@synchronized activeEngine != null
            }
        }
        imageEngines.values.forEach { it.retire() }
        imageEngines.clear()
        val recreated = activeEdgeIp == failedIp && recreateActiveEngineLocked()
        if (recreated) {
            if (fallbackGeneration != null) {
                lastFallbackRotationGeneration = fallbackGeneration
            }
            lastEchEngineRotateAtMs = clockMs()
        }
        recreated
    }

    private fun isInCooldownLocked(nowMs: Long): Boolean {
        if (lastAllFailedAtMs != Long.MIN_VALUE && nowMs - lastAllFailedAtMs < allFailedCooldownMs) {
            return true
        }
        if (lastSwitchAtMs != Long.MIN_VALUE && nowMs - lastSwitchAtMs < switchCooldownMs) {
            return true
        }
        return false
    }

    private fun awaitProbeFuture(
        future: CompletableFuture<ProbeOutcome>,
        cancelCheck: () -> Boolean,
    ): ProbeOutcome? {
        val deadline = clockMs() + probeTotalTimeoutMs + 1000L
        while (!future.isDone) {
            if (cancelCheck()) return null
            val remaining = deadline - clockMs()
            if (remaining <= 0L) return null
            try {
                return future.get(minOf(100L, remaining), TimeUnit.MILLISECONDS)
            } catch (_: java.util.concurrent.TimeoutException) {
                // 继续检查取消状态
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            } catch (_: Throwable) {
                return null
            }
        }
        return runCatching { future.get() }.getOrNull()
    }

    private fun executeProbeAsLeader(
        future: CompletableFuture<ProbeOutcome>,
        failedIp: String,
        force: Boolean,
        cancelCheck: () -> Boolean,
    ): ProbeOutcome {
        val outcome = try {
            // 第一轮仅使用 0ms 可得的 DoH 缓存 + 内置跨网段 Anycast 候选并发探活，
            // 避免在 DoH 端点被阻断的网络下无谓等待 2s DoH 超时才开始探活。
            echCoordinator?.onEngineBuilt()
            val initialCandidates = collectInitialCandidates(failedIp)
            val allAttempts = mutableListOf<ProbeAttempt>()
            allAttempts.addAll(runParallelProbe(initialCandidates, cancelCheck))
            allAttempts.filter { it.edgeIpRestricted }.forEach { restrictedEdgeIps.add(it.ip) }
            var best = pickBestAttempt(allAttempts.filterNot { it.ip in restrictedEdgeIps })
            var echEngineRotateNeeded = false
            var echFallbackGeneration: Long? = null
            if (best == null && echCoordinator != null && echCoordinator.isQuicEchActive() && !cancelCheck()) {
                val echRefresh = echCoordinator.refreshEchConfig(failedIp, force = false, cancelCheck = cancelCheck)
                val refreshFallbackGen = echRefresh.fallbackGeneration
                    ?: if (echRefresh.fallbackPlainQuic) echCoordinator.currentFallbackGeneration() else null
                if (echRefresh.needEngineRotate || refreshFallbackGen != null) {
                    echEngineRotateNeeded = true
                    echFallbackGeneration = refreshFallbackGen
                }
                if ((echRefresh.configUpdated || echRefresh.fallbackPlainQuic) && !cancelCheck()) {
                    allAttempts.addAll(runParallelProbe(initialCandidates.filterNot { it in restrictedEdgeIps }, cancelCheck))
                    allAttempts.filter { it.edgeIpRestricted }.forEach { restrictedEdgeIps.add(it.ip) }
                    best = pickBestAttempt(allAttempts.filterNot { it.ip in restrictedEdgeIps })
                }
            }

            // 仅当首轮候选全部不可达且启用安全 DNS、未取消时，再实时查一次 DoH 补探新 IP。
            if (best == null && !engineUnavailable && !cancelCheck() && dohEnabledProvider()) {
                val liveDohIps = runCatching {
                    dohIpProvider.fetchCandidateIps(DOH_QUERY_TIMEOUT_MS, cancelCheck)
                }.getOrDefault(emptyList())
                val triedSet = initialCandidates.toHashSet()
                val extraCandidates = buildCandidateList(
                    dohIps = liveDohIps.filterNot { it in triedSet || it in restrictedEdgeIps },
                    defaultIps = emptyList(),
                    deprioritizedIp = failedIp,
                ).filterNot { it in restrictedEdgeIps }
                if (extraCandidates.isNotEmpty() && !cancelCheck()) {
                    allAttempts.addAll(runParallelProbe(extraCandidates, cancelCheck))
                    allAttempts.filter { it.edgeIpRestricted }.forEach { restrictedEdgeIps.add(it.ip) }
                    best = pickBestAttempt(allAttempts.filterNot { it.ip in restrictedEdgeIps })
                }
            }

            val attempts = allAttempts.toList()
            val now = clockMs()
            if (best != null && best.ip !in restrictedEdgeIps) {
                val switched: Boolean
                val installed: Boolean
                synchronized(lock) {
                    if (inFlightProbe !== future || future.isCancelled || best.ip in restrictedEdgeIps) {
                        return ProbeOutcome(failedIp, null, false, null, attempts)
                    }
                    val targetChanged = best.ip != activeEdgeIp
                    installed = if (targetChanged) {
                        switchActiveEngineLocked(best.ip, persist = true)
                    } else {
                        if (isValidPublicIpv4(best.ip)) {
                            runCatching { preferredIpStore.save(best.ip) }
                        }
                        if (echEngineRotateNeeded && activeEngine != null) {
                            if (echFallbackGeneration != null) {
                                rotateActiveEngineAfterEchUpdate(activeEdgeIp, fallbackGeneration = echFallbackGeneration)
                            } else {
                                recreateActiveEngineLocked()
                            }
                        } else {
                            true
                        }
                    }
                    switched = targetChanged && installed
                    consecutiveFailures = 0
                    lastAllFailedAtMs = Long.MIN_VALUE
                    if (switched) {
                        lastSwitchAtMs = now
                    }
                }
                Timber.tag(TAG).i(
                    "Edge probe finished: %s -> %s (switched=%s, installed=%s, HTTP %s, proto=%s, %dms)",
                    failedIp,
                    best.ip,
                    switched,
                    installed,
                    best.httpCode,
                    best.protocol,
                    best.elapsedMs,
                )
                ProbeOutcome(
                    previousIp = failedIp,
                    selectedIp = if (installed) best.ip else null,
                    switched = switched,
                    selectedAttempt = if (installed) best else null,
                    attempts = attempts,
                    engineUnavailable = engineUnavailable,
                )
            } else {
                synchronized(lock) {
                    consecutiveFailures = 0
                    if (!force && !cancelCheck()) {
                        lastAllFailedAtMs = now
                    }
                }
                Timber.tag(TAG).w("Edge probe failed on all %d candidates (previous=%s)", attempts.size, failedIp)
                ProbeOutcome(
                    previousIp = failedIp,
                    selectedIp = null,
                    switched = false,
                    selectedAttempt = null,
                    attempts = attempts,
                    engineUnavailable = engineUnavailable,
                )
            }
        } catch (t: Throwable) {
            Timber.tag(TAG).e(t, "Edge probe error")
            ProbeOutcome(
                previousIp = failedIp,
                selectedIp = null,
                switched = false,
                selectedAttempt = null,
                attempts = emptyList(),
                engineUnavailable = engineUnavailable,
            )
        } finally {
            synchronized(lock) {
                if (inFlightProbe === future) {
                    inFlightProbe = null
                }
            }
        }
        future.complete(outcome)
        return outcome
    }

    internal fun collectInitialCandidates(deprioritizedIp: String?): List<String> {
        val cachedDohIps = if (dohEnabledProvider()) {
            runCatching { dohIpProvider.getCachedCandidateIps() }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        return buildCandidateList(
            dohIps = cachedDohIps,
            defaultIps = defaultCandidates,
            deprioritizedIp = deprioritizedIp,
        ).filterNot { it in restrictedEdgeIps }
    }

    private fun runParallelProbe(
        candidates: List<String>,
        cancelCheck: () -> Boolean,
    ): List<ProbeAttempt> {
        if (candidates.isEmpty()) return emptyList()
        val cancelSignal = AtomicBoolean(false)
        val results = CopyOnWriteArrayList<ProbeAttempt>()
        val winner = AtomicReference<ProbeAttempt?>(null)
        val remaining = AtomicInteger(candidates.size)
        val earlyStopLatch = CountDownLatch(1)

        for (ip in candidates) {
            probeExecutor.execute {
                try {
                    if (cancelSignal.get() || cancelCheck()) return@execute
                    val attempt = edgeProbe.probe(ip, perProbeTimeoutMs, cancelSignal)
                    results.add(attempt)
                    if (attempt.isBestQuicOk && winner.compareAndSet(null, attempt)) {
                        cancelSignal.set(true)
                        earlyStopLatch.countDown()
                    }
                } catch (e: UnsatisfiedLinkError) {
                    engineUnavailable = true
                    cancelSignal.set(true)
                    earlyStopLatch.countDown()
                } catch (t: Throwable) {
                    results.add(
                        ProbeAttempt(
                            ip = ip,
                            httpCode = null,
                            protocol = null,
                            elapsedMs = 0L,
                            error = t.message ?: t.javaClass.simpleName,
                        ),
                    )
                } finally {
                    if (remaining.decrementAndGet() == 0) {
                        earlyStopLatch.countDown()
                    }
                }
            }
        }

        val deadline = clockMs() + probeTotalTimeoutMs
        while (earlyStopLatch.count > 0L) {
            if (cancelCheck()) {
                cancelSignal.set(true)
                break
            }
            val waitLeft = deadline - clockMs()
            if (waitLeft <= 0L) {
                cancelSignal.set(true)
                break
            }
            try {
                earlyStopLatch.await(minOf(100L, waitLeft), TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                cancelSignal.set(true)
                Thread.currentThread().interrupt()
                break
            }
        }
        cancelSignal.set(true)
        return results.toList()
    }

    companion object {
        private const val TAG = "CronetEdgeRouter"

        private const val PREF_KEY_PREFERRED_EDGE_IP = "cronet_preferred_edge_ip_v1"
        private const val PROBE_HOST = "app-api.pixiv.net"
        private const val PROBE_URL = "https://app-api.pixiv.net/v1/walkthrough/illusts"
        private const val PROBE_USER_AGENT = "PixivAndroidApp/5.0.234"
        private const val DOH_QUERY_TIMEOUT_MS = 2000L

        internal const val DEFAULT_FAILURE_THRESHOLD = 2
        internal const val DEFAULT_SWITCH_COOLDOWN_MS = 30_000L
        internal const val DEFAULT_ECH_ROTATE_COOLDOWN_MS = 5_000L
        internal const val DEFAULT_ALL_FAILED_COOLDOWN_MS = 60_000L
        internal const val DEFAULT_PROBE_TOTAL_TIMEOUT_MS = 6_000L
        internal const val DEFAULT_PER_PROBE_TIMEOUT_MS = 3_500L

        /**
         * 受 Cronet 直连保护的精确域名列表（唯一事实源）。
         * 实测以下域名均托管在 Cloudflare 上，且同一组 Anycast 边缘 IP 可按 SNI
         * 正确路由，因此 `shouldInterceptHost`、`HostResolverRules` 与 `addQuicHint`
         * 全部由此列表统一生成，避免配置漂移。
         */
        @JvmField
        val DIRECT_CONNECT_HOST_LIST: List<String> = Collections.unmodifiableList(
            listOf(
                "app-api.pixiv.net",
                "oauth.secure.pixiv.net",
                "www.pixiv.net",
                "accounts.pixiv.net",
                "comic.pixiv.net",
                "api.fanbox.cc",
                "www.pixivision.net",
                "embed.pixiv.net",
            ),
        )

        internal const val PXIMG_I_HOST = "i.pximg.net"

        @JvmField
        val DIRECT_CONNECT_HOSTS: Set<String> = Collections.unmodifiableSet(
            LinkedHashSet(DIRECT_CONNECT_HOST_LIST),
        )

        /**
         * 当前生效的直连白名单域名：开启「Pixiv 官方 (Cloudflare CDN)」时额外纳入
         * `i.pximg.net`，复用同一套 Anycast 边缘 IP、QUIC(H3) 与 ECH 配置。
         */
        @JvmStatic
        fun activeDirectConnectHostList(): List<String> =
            if (ImageHostManager.isCloudflareEdgeMode()) {
                DIRECT_CONNECT_HOST_LIST + PXIMG_I_HOST
            } else {
                DIRECT_CONNECT_HOST_LIST
            }

        /**
         * 多网段 Cloudflare Anycast 候选池：
         * 先排 Pixiv / FANBOX 官方 DNS 解析返回的边缘地址，后接跨网段 Anycast 兜底地址，
         * 避免单网段路由劣化或丢包时直连整体不可用。
         */
        @JvmField
        val DEFAULT_EDGE_IPS: List<String> = Collections.unmodifiableList(
            listOf(
                CronetInterceptor.CF_IP_PRIMARY,
                CronetInterceptor.CF_IP_SECONDARY,
                "104.18.41.140",
                "172.64.146.116",
                "104.16.100.1",
                "104.18.0.1",
                "188.114.96.1",
            ),
        )

        private val defaultProbeExecutor: ExecutorService by lazy {
            val counter = AtomicInteger(1)
            Executors.newFixedThreadPool(3, daemonThreadFactory("cronet-edge-probe-", counter))
        }

        private val defaultDohExecutor: ExecutorService by lazy {
            val counter = AtomicInteger(1)
            Executors.newFixedThreadPool(2, daemonThreadFactory("cronet-doh-", counter))
        }

        private val defaultShutdownExecutor: ExecutorService by lazy {
            val counter = AtomicInteger(1)
            Executors.newSingleThreadExecutor(daemonThreadFactory("cronet-engine-shutdown-", counter))
        }

        private val defaultEchEngineRotateExecutor: ExecutorService by lazy {
            val counter = AtomicInteger(1)
            Executors.newSingleThreadExecutor(daemonThreadFactory("cronet-engine-rotate-", counter))
        }

        private val defaultProbeCallbackExecutor: ExecutorService by lazy {
            val counter = AtomicInteger(1)
            Executors.newFixedThreadPool(3, daemonThreadFactory("cronet-probe-cb-", counter))
        }

        private fun daemonThreadFactory(prefix: String, counter: AtomicInteger): ThreadFactory =
            ThreadFactory { r ->
                Thread(r, prefix + counter.getAndIncrement()).apply { isDaemon = true }
            }

        @JvmStatic
        fun buildHostResolverRules(edgeIp: String): String = buildHostResolverRules(edgeIp, activeDirectConnectHostList())

        private fun buildHostResolverRules(edgeIp: String, hosts: List<String>): String {
            require(isValidIpv4Syntax(edgeIp)) { "Invalid IPv4 syntax for HostResolverRules: $edgeIp" }
            return hosts.joinToString(", ") { host -> "MAP $host $edgeIp" }
        }

        private val clearedBrokenAltSvcDirs = ConcurrentHashMap.newKeySet<String>()

        @JvmStatic
        internal fun clearBrokenAlternativeServicesIfNeeded(storageDir: File?, alpnMode: CronetAlpnMode) {
            if (storageDir == null) return
            if (alpnMode != CronetAlpnMode.AUTO || clearedBrokenAltSvcDirs.add(storageDir.absolutePath)) {
                clearBrokenAlternativeServices(storageDir)
            }
        }

        @JvmStatic
        internal fun clearBrokenAlternativeServices(storageDir: File?) {
            val prefsFile = storageDir?.let { File(it, "prefs/local_prefs.json") } ?: return
            if (!prefsFile.isFile) return
            runCatching {
                val root = com.google.gson.JsonParser.parseString(prefsFile.readText()).asJsonObject
                val props = root.getAsJsonObject("net")?.getAsJsonObject("http_server_properties") ?: return
                if (props.remove("broken_alternative_services") != null) {
                    prefsFile.writeText(root.toString())
                    Timber.tag("CronetEdgeRouter").i("Cleared persisted broken_alternative_services before H3 engine build")
                }
            }.onFailure { failure ->
                Timber.tag("CronetEdgeRouter").w(failure, "Failed to clear broken_alternative_services")
            }
        }

        @JvmStatic
        @JvmOverloads
        fun buildExperimentalOptions(edgeIp: String, alpnMode: CronetAlpnMode = CronetAlpnMode.AUTO): String =
            buildExperimentalOptions(edgeIp, alpnMode, activeDirectConnectHostList())

        private fun buildExperimentalOptions(edgeIp: String, alpnMode: CronetAlpnMode, hosts: List<String>): String {
            val rules = buildHostResolverRules(edgeIp, hosts)
            val backoffOption = if (alpnMode != CronetAlpnMode.AUTO) {
                ",\"exponential_backoff_on_initial_delay\":false"
            } else {
                ""
            }
            val forceQuicOrigins = if (alpnMode == CronetAlpnMode.H3) {
                val origins = hosts.joinToString(",") { host -> "$host:443" }
                ",\"origins_to_force_quic_on\":\"$origins\""
            } else {
                ""
            }
            // 1. HostResolverRules：把全部白名单域名统一映射到当前活跃的 Cloudflare 边缘 IP。
            // 2. QUIC 参数（经 libcronet url_request_context_config 确认支持）：
            //    - retry_without_alt_svc_on_quic_errors=false：QUIC 偶发失败时不要静默退回必遭
            //      TCP RST 的路径，让故障清晰上浮给 CronetEdgeRouter 计次与容灾切节点；
            //    - initial_delay_for_broken_alternative_service_seconds=1：避免单次 UDP 抖动把
            //      该域名的 QUIC 封禁默认的 300 秒；
            //    - store_server_configs_in_properties=true + max_server_configs_stored_in_properties=16：
            //      持久化白名单域名的 QUIC ServerConfig，加速复连握手；
            //    - 非 AUTO 模式下关闭 exponential_backoff_on_initial_delay；
            //    - 仅 H3 严格模式下设置 origins_to_force_quic_on，避免 Cronet 在首连时抢跑 TCP HTTP/1.1。
            return "{\"HostResolverRules\":{\"host_resolver_rules\":\"$rules\"}," +
                "\"QUIC\":{" +
                "\"retry_without_alt_svc_on_quic_errors\":false," +
                "\"initial_delay_for_broken_alternative_service_seconds\":1," +
                "\"store_server_configs_in_properties\":true," +
                "\"max_server_configs_stored_in_properties\":16" +
                backoffOption +
                forceQuicOrigins +
                "}}"
        }

        @JvmStatic
        fun isQuicProtocol(protocol: String?): Boolean {
            if (protocol.isNullOrEmpty()) return false
            val lower = protocol.lowercase(Locale.US)
            return lower == "h3" || lower.startsWith("h3-") || lower.startsWith("quic")
        }

        @JvmStatic
        fun isFailoverTrigger(error: Throwable?): Boolean {
            var current = error
            var depth = 0
            while (current != null && depth < 8) {
                when (current) {
                    is NetworkException -> {
                        val code = current.errorCode
                        return code != NetworkException.ERROR_INTERNET_DISCONNECTED &&
                            code != NetworkException.ERROR_NETWORK_CHANGED
                    }

                    is SocketTimeoutException -> return true
                    is CronetException -> return true
                    is InterruptedIOException -> return false
                }
                current = current.cause
                depth++
            }
            return false
        }

        @JvmStatic
        fun isValidIpv4Syntax(ip: String?): Boolean = parseIpv4Octets(ip) != null

        /**
         * 过滤掉私网、回环、链路本地、CGNAT、代理 fake-ip（198.18.0.0/15）、文档保留段与组播地址，
         * 防止本地 DNS 污染或代理假地址混入边缘候选池。
         */
        @JvmStatic
        fun isValidPublicIpv4(ip: String?): Boolean {
            val o = parseIpv4Octets(ip) ?: return false
            val a = o[0]
            val b = o[1]
            val c = o[2]
            if (a == 0 || a == 10 || a == 127) return false
            if (a == 100 && b in 64..127) return false // CGNAT 100.64.0.0/10
            if (a == 169 && b == 254) return false // Link-local 169.254.0.0/16
            if (a == 172 && b in 16..31) return false // RFC1918 172.16.0.0/12
            if (a == 192 && b == 0 && c == 0) return false // IETF protocol assignments
            if (a == 192 && b == 0 && c == 2) return false // TEST-NET-1
            if (a == 192 && b == 168) return false // RFC1918 192.168.0.0/16
            if (a == 198 && b in 18..19) return false // Benchmark / fake-ip 198.18.0.0/15
            if (a == 198 && b == 51 && c == 100) return false // TEST-NET-2
            if (a == 203 && b == 0 && c == 113) return false // TEST-NET-3
            if (a >= 224) return false // Multicast & Reserved
            return true
        }

        private fun parseIpv4Octets(ip: String?): IntArray? {
            if (ip.isNullOrEmpty() || ip.length > 15) return null
            val parts = ip.split('.')
            if (parts.size != 4) return null
            val out = IntArray(4)
            for (i in 0..3) {
                val part = parts[i]
                if (part.isEmpty() || part.length > 3) return null
                if (part.length > 1 && part[0] == '0') return null
                var value = 0
                for (ch in part) {
                    if (ch !in '0'..'9') return null
                    value = value * 10 + (ch - '0')
                }
                if (value > 255) return null
                out[i] = value
            }
            return out
        }

        internal fun buildCandidateList(
            dohIps: List<String>,
            defaultIps: List<String>,
            deprioritizedIp: String?,
        ): List<String> {
            val ordered = LinkedHashSet<String>()
            for (ip in dohIps) {
                if (isValidPublicIpv4(ip)) ordered.add(ip)
            }
            for (ip in defaultIps) {
                if (isValidPublicIpv4(ip)) ordered.add(ip)
            }
            if (deprioritizedIp != null && ordered.size > 1 && ordered.remove(deprioritizedIp)) {
                ordered.add(deprioritizedIp)
            }
            return ordered.toList()
        }

        internal fun pickBestAttempt(attempts: List<ProbeAttempt>): ProbeAttempt? = attempts
            .filter { it.isReachable }
            .minWithOrNull(compareBy<ProbeAttempt> { it.tier ?: Int.MAX_VALUE }.thenBy { it.elapsedMs })

        /** 轻量读取上次持久化的优选边缘 IP（不初始化 CronetEngine，不加载原生库）。 */
        @JvmStatic
        fun peekPreferredEdgeIp(): String = peekPreferredEdgeIp(image = false, includeDiscovered = false)

        @JvmStatic
        fun peekDiscoveredEdgeIp(image: Boolean): String = peekPreferredEdgeIp(image, includeDiscovered = true)

        private fun peekPreferredEdgeIp(image: Boolean, includeDiscovered: Boolean): String {
            val userPreferred = CfPreferredEdgeStore.activeIpv4OrNull()
            if (userPreferred != null && isValidPublicIpv4(userPreferred)) {
                return userPreferred
            }
            val discovered = if (includeDiscovered) CfDiscoveredEdges.load() else null
            val persisted = (if (image) discovered?.imageIp else discovered?.apiIp) ?: MmkvPreferredIpStore(image).load()
            return if (persisted != null && isValidPublicIpv4(persisted)) {
                persisted
            } else {
                CronetInterceptor.CF_IP_PRIMARY
            }
        }

        @JvmStatic
        fun createDefault(context: Context): CronetEdgeRouter {
            val appContext = context.applicationContext ?: context
            return createDefault(appContext, CronetEchCoordinator.createDefault(appContext), image = false)
        }

        internal fun imageEdgeForUrl(imageUrl: String, edges: List<String>): String =
            edges[Math.floorMod(imageUrl.hashCode(), edges.size)]

        private fun createDefault(
            appContext: Context,
            echCoordinator: CronetEchCoordinator,
            image: Boolean,
        ): CronetEdgeRouter {
            val alpnMode = CronetAlpnMode.fromId(Shaft.sSettings?.cronetAlpnMode)
            val allocator = DirectoryStorageAllocator(File(appContext.cacheDir, if (image) "cronet-image" else "cronet"))
            val engineFactory = object : EngineFactory {
                override fun create(edgeIp: String, storageDir: File?): CronetEngine =
                    buildCronetEngine(appContext, edgeIp, storageDir, alpnMode)
            }
            val edgeProbe = object : EdgeProbe {
                override fun probe(
                    edgeIp: String,
                    timeoutMs: Long,
                    cancelSignal: AtomicBoolean,
                ): ProbeAttempt {
                    if (!image) return probeEdgeWithCronet(appContext, edgeIp, timeoutMs, cancelSignal, alpnMode)
                    val attempt = probeEdgeWithCronet(
                        appContext,
                        edgeIp,
                        timeoutMs,
                        cancelSignal,
                        alpnMode,
                        ImageProbeSample.ILLUST_URL.toHttpUrl(),
                        Params.IMAGE_REFERER,
                    )
                    val code = attempt.httpCode
                    return when {
                        attempt.edgeIpRestricted -> attempt.copy(
                            httpCode = null,
                            error = "Image probe CF Error 1034 (edge IP restricted)",
                        )
                        code != null && code !in 200..299 -> attempt.copy(
                            httpCode = null,
                            error = "Image probe HTTP $code",
                        )
                        else -> attempt
                    }
                }
            }
            val dohProvider = DefaultDohIpProvider()
            val store = MmkvPreferredIpStore(image)
            return CronetEdgeRouter(
                engineFactory = engineFactory,
                edgeProbe = edgeProbe,
                dohIpProvider = dohProvider,
                preferredIpStore = store,
                storageAllocator = allocator,
                echCoordinator = echCoordinator,
                alpnMode = alpnMode,
                discoveredIpProvider = {
                    CfDiscoveredEdges.load().let { if (image) it.imageIp else it.apiIp }
                },
                imageRouterFactory = if (image) null else ({ createDefault(appContext, echCoordinator, image = true) }),
                isImageLoadingRouter = image,
                imageProtocolEngineFactory = if (image) {
                    { ip, dir, mode -> buildCronetEngine(appContext, ip, dir, mode) }
                } else {
                    null
                },
                onRestrictedEdgeEvicted = { ip ->
                    if (image) {
                        CfDiscoveredEdges.removeImageIp(ip)
                    } else {
                        CfDiscoveredEdges.removeApiIp(ip)
                    }
                },
            )
        }

        internal fun forImageMeasurement(context: Context, ip: String, mode: CronetAlpnMode): CronetEdgeRouter =
            CronetEdgeRouter(
                engineFactory = object : EngineFactory {
                    override fun create(edgeIp: String, storageDir: File?): CronetEngine =
                        buildCronetEngine(context, edgeIp, null, mode)
                },
                edgeProbe = object : EdgeProbe {
                    override fun probe(edgeIp: String, timeoutMs: Long, cancelSignal: AtomicBoolean): ProbeAttempt =
                        error("A pinned image measurement cannot switch edge")
                },
                dohIpProvider = object : DohIpProvider {
                    override fun fetchCandidateIps(timeoutMs: Long, cancelCheck: () -> Boolean): List<String> = emptyList()
                },
                preferredIpStore = object : PreferredIpStore {
                    override fun load(): String? = null
                    override fun save(ip: String) = Unit
                },
                storageAllocator = object : StorageAllocator {
                    override fun allocate(): File? = null
                    override fun release(dir: File?) = Unit
                },
                defaultCandidates = listOf(ip),
                failureThreshold = Int.MAX_VALUE,
                dohEnabledProvider = { false },
                userPreferredIpProvider = { null },
                alpnMode = mode,
            )

        @Suppress("DEPRECATION")
        private fun buildCronetEngine(
            context: Context,
            edgeIp: String,
            storageDir: File?,
            alpnMode: CronetAlpnMode,
        ): CronetEngine {
            val builder = org.chromium.net.ExperimentalCronetEngine.Builder(context)
                .enableQuic(alpnMode.quicEnabled)
                .enableHttp2(alpnMode.http2Enabled)
                .setExperimentalOptions(buildExperimentalOptions(edgeIp, alpnMode))
            if (storageDir != null) {
                if (!storageDir.exists()) {
                    storageDir.mkdirs()
                }
                clearBrokenAlternativeServicesIfNeeded(storageDir, alpnMode)
                builder.setStoragePath(storageDir.absolutePath)
            }
            if (alpnMode.quicEnabled) {
                for (host in activeDirectConnectHostList()) {
                    builder.addQuicHint(host, 443, 443)
                }
            }
            return builder.build()
        }

        internal fun probeTraceWithCronet(
            context: Context,
            edgeIp: String,
            target: HttpUrl,
            timeoutMs: Long,
            cancelSignal: AtomicBoolean,
            mode: CronetAlpnMode,
        ): ProbeAttempt = probeEdgeWithCronet(context, edgeIp, timeoutMs, cancelSignal, mode, target)

        internal fun probeApiEdgeWithCronet(
            context: Context,
            edgeIp: String,
            timeoutMs: Long,
            cancelSignal: AtomicBoolean,
            mode: CronetAlpnMode,
        ): ProbeAttempt = probeEdgeWithCronet(context, edgeIp, timeoutMs, cancelSignal, mode, traceTarget = null)

        /**
         * 用无盘临时 CronetEngine 对指定边缘 IP 发起真实业务探活：
         * 仅读取响应头（拿到状态码和协商协议即取消响应体读取），等待终态回调后再安全 shutdown。
         */
        @Suppress("DEPRECATION")
        private fun probeEdgeWithCronet(
            context: Context,
            edgeIp: String,
            timeoutMs: Long,
            cancelSignal: AtomicBoolean,
            alpnMode: CronetAlpnMode,
            traceTarget: HttpUrl? = null,
            referer: String? = null,
        ): ProbeAttempt {
            val startMs = SystemClock.elapsedRealtime()
            if (cancelSignal.get()) {
                return ProbeAttempt(edgeIp, null, null, 1L, "cancelled")
            }
            val probeEngine = org.chromium.net.ExperimentalCronetEngine.Builder(context)
                .enableQuic(alpnMode.quicEnabled)
                .enableHttp2(alpnMode.http2Enabled)
                .apply { if (alpnMode.quicEnabled) addQuicHint(traceTarget?.host ?: PROBE_HOST, 443, 443) }
                .setExperimentalOptions(
                    if (traceTarget == null) {
                        buildExperimentalOptions(edgeIp, alpnMode)
                    } else {
                        buildExperimentalOptions(edgeIp, alpnMode, listOf(traceTarget.host))
                    },
                )
                .build()

            val traceStartedAtMs = SystemClock.elapsedRealtime()
            val responseInfoRef = AtomicReference<UrlResponseInfo?>(null)
            val headersElapsedMs = AtomicLong()
            val errorRef = AtomicReference<Throwable?>(null)
            val restrictedSnippet = ByteArray(CfBlockDetector.EDGE_RESTRICTED_BODY_PEEK_BYTES.toInt())
            val restrictedSnippetLen = AtomicInteger(0)
            val restrictedBodyCompleted = AtomicBoolean(false)
            val finishedLatch = CountDownLatch(1)
            val shutdownSubmitted = AtomicBoolean(false)

            fun scheduleProbeShutdown() {
                if (shutdownSubmitted.compareAndSet(false, true)) {
                    defaultShutdownExecutor.execute {
                        runCatching { probeEngine.shutdown() }
                    }
                }
            }

            if (cancelSignal.get()) {
                scheduleProbeShutdown()
                val elapsed = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)
                return ProbeAttempt(edgeIp, null, null, elapsed, "cancelled")
            }

            var requestStarted = false
            try {
                val request = probeEngine.newUrlRequestBuilder(
                    traceTarget?.toString() ?: PROBE_URL,
                    object : UrlRequest.Callback() {
                        override fun onRedirectReceived(
                            req: UrlRequest,
                            info: UrlResponseInfo,
                            newLocationUrl: String,
                        ) {
                            responseInfoRef.compareAndSet(null, info)
                            req.cancel()
                        }

                        override fun onResponseStarted(req: UrlRequest, info: UrlResponseInfo) {
                            headersElapsedMs.set((SystemClock.elapsedRealtime() - traceStartedAtMs).coerceAtLeast(1L))
                            responseInfoRef.compareAndSet(null, info)
                            val headers = headersFrom(info)
                            if (CfBlockDetector.mayBeCfEdgeIpRestricted(info.httpStatusCode, headers)) {
                                // 疑似 CF Error 1034（HTTP 403 text/plain 且无源站头）：只读前 64 字节确认正文，
                                // 避免误把受限节点当作可用边缘放行。
                                req.read(ByteBuffer.allocateDirect(restrictedSnippet.size))
                            } else {
                                // 已拿到状态码和协商协议，无需下载正文，直接取消以缩短探活耗时。
                                req.cancel()
                            }
                        }

                        override fun onReadCompleted(
                            req: UrlRequest,
                            info: UrlResponseInfo,
                            byteBuffer: ByteBuffer,
                        ) {
                            byteBuffer.flip()
                            val current = restrictedSnippetLen.get()
                            val toCopy = minOf(byteBuffer.remaining(), restrictedSnippet.size - current)
                            if (toCopy > 0) {
                                byteBuffer.get(restrictedSnippet, current, toCopy)
                                restrictedSnippetLen.set(current + toCopy)
                            }
                            if (restrictedSnippetLen.get() >= restrictedSnippet.size) {
                                restrictedBodyCompleted.set(true)
                                req.cancel()
                            } else {
                                byteBuffer.clear()
                                req.read(byteBuffer)
                            }
                        }

                        override fun onSucceeded(req: UrlRequest, info: UrlResponseInfo) {
                            restrictedBodyCompleted.set(true)
                            responseInfoRef.compareAndSet(null, info)
                            finishedLatch.countDown()
                            scheduleProbeShutdown()
                        }

                        override fun onFailed(
                            req: UrlRequest,
                            info: UrlResponseInfo?,
                            error: CronetException,
                        ) {
                            errorRef.compareAndSet(null, error)
                            finishedLatch.countDown()
                            scheduleProbeShutdown()
                        }

                        override fun onCanceled(req: UrlRequest, info: UrlResponseInfo?) {
                            if (info != null) {
                                responseInfoRef.compareAndSet(null, info)
                            }
                            finishedLatch.countDown()
                            scheduleProbeShutdown()
                        }
                    },
                    defaultProbeCallbackExecutor,
                )
                    .addHeader("User-Agent", PROBE_USER_AGENT)
                    .apply { if (referer != null) addHeader("Referer", referer) }
                    .build()

                request.start()
                requestStarted = true
                val deadline = startMs + timeoutMs
                while (finishedLatch.count > 0L) {
                    if (cancelSignal.get()) {
                        request.cancel()
                        break
                    }
                    val remaining = deadline - SystemClock.elapsedRealtime()
                    if (remaining <= 0L) {
                        request.cancel()
                        break
                    }
                    try {
                        finishedLatch.await(minOf(100L, remaining), TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        request.cancel()
                        Thread.currentThread().interrupt()
                        break
                    }
                }

                // 最多再短暂等待一次终态回调，保证取消时也能及时触发 shutdown。
                if (finishedLatch.count > 0L) {
                    runCatching { finishedLatch.await(300L, TimeUnit.MILLISECONDS) }
                }
                if (finishedLatch.count == 0L) {
                    scheduleProbeShutdown()
                }
            } finally {
                if (!requestStarted) {
                    scheduleProbeShutdown()
                }
            }

            val elapsed = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)
            val info = responseInfoRef.get()
            if (info != null) {
                val protocol = info.negotiatedProtocol
                if (!alpnMode.accepts(protocol)) {
                    return ProbeAttempt(edgeIp, null, protocol, elapsed, alpnMode.mismatchMessage(protocol))
                }
                val headers = headersFrom(info)
                val reachedOrigin = CfBlockDetector.reachedOrigin(headers)
                val snippetLen = restrictedSnippetLen.get()
                val mayBeRestricted = CfBlockDetector.mayBeCfEdgeIpRestricted(info.httpStatusCode, headers)
                if (mayBeRestricted && snippetLen == 0 && !restrictedBodyCompleted.get()) {
                    val err = errorRef.get()
                    val incompleteReason = when {
                        err != null -> err.message ?: err.javaClass.simpleName
                        cancelSignal.get() -> "cancelled"
                        else -> "timeout"
                    }
                    return ProbeAttempt(
                        ip = edgeIp,
                        httpCode = null,
                        protocol = protocol,
                        elapsedMs = elapsed,
                        error = "403 text/plain body incomplete ($incompleteReason)",
                        reachedOrigin = false,
                        edgeIpRestricted = false,
                    )
                }
                val bodySnippet = if (snippetLen > 0) String(restrictedSnippet, 0, snippetLen, Charsets.UTF_8) else null
                val edgeIpRestricted = CfBlockDetector.isCfEdgeIpRestricted(info.httpStatusCode, headers, bodySnippet)
                return ProbeAttempt(
                    ip = edgeIp,
                    httpCode = info.httpStatusCode,
                    protocol = protocol,
                    elapsedMs = headersElapsedMs.get().takeIf { it > 0 } ?: elapsed,
                    error = if (edgeIpRestricted) "CF Error 1034 (edge IP restricted)" else null,
                    traceResponseHeaders = if (info.httpStatusCode !in 200..299) {
                        listOf("server", "cf-ray", "cf-mitigated").joinToString(" ") { name ->
                            val value = info.allHeaders.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }
                                ?.value?.firstOrNull().orEmpty().ifBlank { "-" }
                            "$name=$value"
                        }
                    } else {
                        null
                    },
                    reachedOrigin = reachedOrigin,
                    edgeIpRestricted = edgeIpRestricted,
                )
            }
            val err = errorRef.get()
            val errMsg = when {
                err != null -> err.message ?: err.javaClass.simpleName
                cancelSignal.get() -> "cancelled"
                else -> "timeout"
            }
            return ProbeAttempt(
                ip = edgeIp,
                httpCode = null,
                protocol = null,
                elapsedMs = elapsed,
                error = errMsg,
            )
        }

        internal fun headersFrom(allHeaders: Map<String, List<String>>): Headers {
            val builder = Headers.Builder()
            for ((name, values) in allHeaders) {
                for (value in values) {
                    runCatching { builder.addUnsafeNonAscii(name, value) }
                }
            }
            return builder.build()
        }

        private fun headersFrom(info: UrlResponseInfo): Headers = headersFrom(info.allHeaders)
    }

    /**
     * 主引擎存储目录分配器：
     * 优先复用固定目录 `cronet/active` 保留跨进程 QUIC 缓存；若容灾切换瞬间旧引擎仍在
     * 排空在途请求而占用 `active`，自动分配独立 `cronet/slot_<n>`，规避 Cronet
     * `Disk cache storage path already in use` 异常。
     */
    internal class DirectoryStorageAllocator(
        private val rootDir: File,
    ) : StorageAllocator {
        private val inUse = ConcurrentHashMap.newKeySet<String>()
        private val slotSeq = AtomicInteger(1)
        private val cleanedStaleSlots = AtomicBoolean(false)

        override fun allocate(): File {
            if (!rootDir.exists()) {
                rootDir.mkdirs()
            }
            if (cleanedStaleSlots.compareAndSet(false, true)) {
                cleanupStaleSlots()
            }
            val primary = File(rootDir, "active")
            if (inUse.add(primary.absolutePath)) {
                primary.mkdirs()
                return primary
            }
            while (true) {
                val slot = File(rootDir, "slot_${slotSeq.getAndIncrement()}")
                if (inUse.add(slot.absolutePath)) {
                    slot.mkdirs()
                    return slot
                }
            }
        }

        override fun release(dir: File?) {
            if (dir == null) return
            inUse.remove(dir.absolutePath)
            if (dir.name.startsWith("slot_")) {
                runCatching { dir.deleteRecursively() }
            }
        }

        private fun cleanupStaleSlots() {
            val children = rootDir.listFiles() ?: return
            for (child in children) {
                if (child.isDirectory && child.name.startsWith("slot_")) {
                    runCatching { child.deleteRecursively() }
                }
            }
        }
    }

    private class MmkvPreferredIpStore(private val image: Boolean) : PreferredIpStore {
        private val key = if (image) "${PREF_KEY_PREFERRED_EDGE_IP}_image" else PREF_KEY_PREFERRED_EDGE_IP

        override fun load(): String? = runCatching {
            val store = MMKV.defaultMMKV()
            store?.decodeString(key, null) ?: store?.decodeString(PREF_KEY_PREFERRED_EDGE_IP, null)
        }.getOrNull()

        override fun save(ip: String) {
            runCatching {
                MMKV.defaultMMKV()?.encode(key, ip)
            }
        }

        override fun clearIfMatches(ip: String) {
            runCatching {
                val store = MMKV.defaultMMKV() ?: return
                if (store.decodeString(key, null) == ip) {
                    store.removeValueForKey(key)
                }
            }
        }
    }

    /**
     * 安全 DNS（DoH）开启时，优先零开销读取 [HttpDns] 已缓存的解析结果；
     * 若缓存为空，则向已知纯净 DoH 端点并发短超时拉取 A 记录作为候选补充。
     */
    private class DefaultDohIpProvider : DohIpProvider {
        override fun getCachedCandidateIps(): List<String> = runCatching { HttpDns.getInstance().cachedApiIpv4s }
            .getOrDefault(emptyList())
            .filter { isValidPublicIpv4(it) }

        override fun fetchCandidateIps(timeoutMs: Long, cancelCheck: () -> Boolean): List<String> {
            val endpoints = DohEndpointConfig.getActiveEndpoints()
            if (endpoints.isEmpty()) return emptyList()
            val collected = CopyOnWriteArrayList<String>()
            val latch = CountDownLatch(endpoints.size)
            for (endpoint in endpoints) {
                defaultDohExecutor.execute {
                    try {
                        if (cancelCheck()) return@execute
                        val ips = DohService.queryARecordsBlocking(
                            endpointUrl = endpoint.url,
                            hostname = PROBE_HOST,
                            alpnOrder = DohEndpointConfig.getAlpnOrder(endpoint),
                            h3TimeoutMs = DohEndpointConfig.normalizeH3TimeoutMs(endpoint.h3TimeoutMs),
                        )
                        for (ip in ips) {
                            if (isValidPublicIpv4(ip)) {
                                collected.add(ip)
                            }
                        }
                    } catch (_: Throwable) {
                        // DoH 不可达时静默跳过，由内置 Anycast 候选池兜底
                    } finally {
                        latch.countDown()
                    }
                }
            }
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (latch.count > 0L && !cancelCheck()) {
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0L) break
                try {
                    latch.await(minOf(100L, remaining), TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            return collected.distinct()
        }
    }
}
