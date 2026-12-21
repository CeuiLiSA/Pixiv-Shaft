package ceui.lisa.http

import android.os.SystemClock
import ceui.lisa.activities.Shaft
import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.google.gson.stream.MalformedJsonException
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.Inet4Address
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Call as OkHttpCall
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.ResponseBody
import org.chromium.net.CronetEngine
import org.chromium.net.CronetException
import org.chromium.net.UrlRequest
import org.chromium.net.UrlResponseInfo
import retrofit2.Call
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.GET
import retrofit2.http.Headers
import retrofit2.http.Query
import retrofit2.http.Url

class DohAllTimedOutException(cause: Throwable? = null) :
    SocketTimeoutException(cause?.message ?: "DoH request timed out") {
    init {
        if (cause != null) initCause(cause)
    }
}

data class DohQueryResult(
    val ips: List<String>,
    val negotiatedProtocol: String?,
    val connectedIpv4: String? = null,
)

internal class DohConnectionTrace {
    @Volatile
    var connectedIpv4: String? = null
}

/**
 * 有界、引用计数的 DoH CronetEngine 池：
 * - 非固定 IP 端点复用单个默认引擎；
 * - 固定 IP 端点（如 cloudflare-dns.com）按 LRU 最多保留 [MAX_PINNED_ENGINES] 个引擎，
 *   避免系统 DNS 轮询（2 个 Anycast IP 交替）抖动，同时防止优选域名 IP 轮换或切网导致
 *   原生 CronetEngine、线程与磁盘缓存目录无限泄漏；
 * - 被淘汰引擎待全部在途 UrlRequest 到达终态回调后再在独立线程安全 shutdown 并清理目录。
 */
internal class DohCronetEnginePool(
    private val maxPinnedEngines: Int = MAX_PINNED_ENGINES,
    private val engineFactory: (pinnedHost: String?, pinnedIpv4: String?, storageDir: File?) -> CronetEngine?,
    private val storageAllocator: StorageAllocator,
    private val shutdownExecutor: (Runnable) -> Unit,
) {
    interface StorageAllocator {
        fun allocateDefault(): File?
        fun allocatePinned(): File?
        fun releasePinned(dir: File?)
    }

    internal class ManagedEngine(
        val engine: CronetEngine,
        private val storageDir: File?,
        private val releaseDir: ((File?) -> Unit)?,
        private val shutdownExecutor: (Runnable) -> Unit,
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
                true
            }
        }

        /** 仅在调用方已持有活跃引用时为子请求增加计数，确保终态回调前不会触发 shutdown。 */
        fun retainHeld() = synchronized(stateLock) {
            check(!shutdownScheduled && inFlight > 0)
            inFlight++
        }

        fun release() {
            val shouldShutdown = synchronized(stateLock) {
                if (inFlight > 0) {
                    inFlight--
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
            shutdownExecutor(
                Runnable {
                    try {
                        engine.shutdown()
                    } catch (_: Throwable) {
                        // best-effort shutdown of retired CronetEngine
                    } finally {
                        releaseDir?.invoke(storageDir)
                    }
                }
            )
        }
    }

    private val lock = Any()
    private var defaultEngine: ManagedEngine? = null
    private val pinnedEngines = LinkedHashMap<String, ManagedEngine>(maxPinnedEngines + 1, 0.75f, true)

    fun acquire(pinnedHost: String? = null, pinnedIpv4: String? = null): ManagedEngine? {
        val hasPin = !pinnedHost.isNullOrBlank() && !pinnedIpv4.isNullOrBlank()
        if (!hasPin) {
            synchronized(lock) {
                defaultEngine?.let { existing ->
                    if (existing.tryAcquire()) return existing
                }
                val storageDir = storageAllocator.allocateDefault()
                val engine = engineFactory(null, null, storageDir) ?: return null
                val managed = ManagedEngine(
                    engine = engine,
                    storageDir = storageDir,
                    releaseDir = null,
                    shutdownExecutor = shutdownExecutor,
                )
                defaultEngine = managed
                return if (managed.tryAcquire()) managed else null
            }
        }

        val cacheKey = "pin:$pinnedHost=$pinnedIpv4"
        var evicted: ManagedEngine? = null
        val acquired = synchronized(lock) {
            pinnedEngines[cacheKey]?.let { existing ->
                if (existing.tryAcquire()) return existing
                pinnedEngines.remove(cacheKey)
            }
            val storageDir = storageAllocator.allocatePinned()
            val engine = try {
                engineFactory(pinnedHost, pinnedIpv4, storageDir)
            } catch (t: Throwable) {
                storageAllocator.releasePinned(storageDir)
                throw t
            }
            if (engine == null) {
                storageAllocator.releasePinned(storageDir)
                return null
            }
            val managed = ManagedEngine(
                engine = engine,
                storageDir = storageDir,
                releaseDir = { storageAllocator.releasePinned(it) },
                shutdownExecutor = shutdownExecutor,
            )
            pinnedEngines[cacheKey] = managed
            if (pinnedEngines.size > maxPinnedEngines) {
                val eldest = pinnedEngines.entries.iterator()
                if (eldest.hasNext()) {
                    evicted = eldest.next().value
                    eldest.remove()
                }
            }
            if (managed.tryAcquire()) managed else null
        }
        evicted?.retire()
        return acquired
    }

    companion object {
        internal const val MAX_PINNED_ENGINES = 4
    }
}

internal class DohCronetStorageAllocator(
    private val cacheRoot: File,
) : DohCronetEnginePool.StorageAllocator {
    private val slotSeq = AtomicInteger(1)
    private val cleanedStale = AtomicBoolean(false)

    override fun allocateDefault(): File? = ensureDir(File(cacheRoot, "cronet_doh"))

    override fun allocatePinned(): File? {
        if (cleanedStale.compareAndSet(false, true)) {
            cleanupStalePinnedDirs()
        }
        return ensureDir(File(cacheRoot, "cronet_doh_pin_slot_${slotSeq.getAndIncrement()}"))
    }

    override fun releasePinned(dir: File?) {
        if (dir != null && dir.name.startsWith("cronet_doh_pin_")) {
            runCatching { dir.deleteRecursively() }
        }
    }

    private fun cleanupStalePinnedDirs() {
        val children = cacheRoot.listFiles() ?: return
        for (child in children) {
            if (child.isDirectory && child.name.startsWith("cronet_doh_pin_")) {
                runCatching { child.deleteRecursively() }
            }
        }
    }

    private fun ensureDir(dir: File): File? = if (dir.isDirectory || dir.mkdirs()) dir else null
}

internal class DohPathSelector(
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
) {
    private class EndpointPathState {
        var lastSuccessProtocol: DohAlpnProtocol? = null
        var lastSuccessAtMs: Long = 0L
        var consecutiveAllFailed: Int = 0
        var degradedAtMs: Long = 0L
    }

    private val generation = AtomicLong(0L)
    private val states = ConcurrentHashMap<String, EndpointPathState>()

    private fun keyFor(endpointUrl: String): String = endpointUrl.trim().lowercase(Locale.ROOT)

    fun currentGeneration(): Long = generation.get()

    fun selectAttemptOrder(
        endpointUrl: String,
        configuredOrder: List<DohAlpnProtocol>,
    ): List<DohAlpnProtocol> {
        val order = configuredOrder.ifEmpty { DohEndpointConfig.DEFAULT_ALPN_ORDER }
        val state = states[keyFor(endpointUrl)] ?: return order
        val now = clockMs()
        synchronized(state) {
            val cached = state.lastSuccessProtocol
            if (cached != null) {
                if (now - state.lastSuccessAtMs < DohService.PATH_CACHE_TTL_MS) {
                    if (cached in order) {
                        return listOf(cached) + order.filter { it != cached }
                    }
                } else {
                    state.lastSuccessProtocol = null
                    state.lastSuccessAtMs = 0L
                }
            }
            if (state.consecutiveAllFailed >= DohService.CONSECUTIVE_ALL_FAILED_THRESHOLD) {
                if (now - state.degradedAtMs < DohService.PATH_CACHE_TTL_MS) {
                    return listOf(order.first())
                }
                // 冷却期届满：放行一次全路径探测，并刷新冷却计时避免并发重复全路径探测
                state.degradedAtMs = now
            }
            return order
        }
    }

    fun recordSuccess(
        endpointUrl: String,
        negotiatedProtocol: String?,
        attemptedProtocol: DohAlpnProtocol,
        expectedGeneration: Long = generation.get(),
    ) {
        if (generation.get() != expectedGeneration) return
        val winner = DohAlpnProtocol.fromId(negotiatedProtocol) ?: attemptedProtocol
        val state = states.getOrPut(keyFor(endpointUrl)) { EndpointPathState() }
        val now = clockMs()
        synchronized(state) {
            if (generation.get() != expectedGeneration) return
            state.lastSuccessProtocol = winner
            state.lastSuccessAtMs = now
            state.consecutiveAllFailed = 0
            state.degradedAtMs = 0L
        }
    }

    fun recordAllFailed(
        endpointUrl: String,
        expectedGeneration: Long = generation.get(),
    ) {
        if (generation.get() != expectedGeneration) return
        val state = states.getOrPut(keyFor(endpointUrl)) { EndpointPathState() }
        val now = clockMs()
        synchronized(state) {
            if (generation.get() != expectedGeneration) return
            state.lastSuccessProtocol = null
            state.lastSuccessAtMs = 0L
            state.consecutiveAllFailed++
            if (state.consecutiveAllFailed == DohService.CONSECUTIVE_ALL_FAILED_THRESHOLD) {
                state.degradedAtMs = now
            }
        }
    }

    fun reset() {
        generation.incrementAndGet()
        states.clear()
    }
}

sealed class DohProbeResult {
    data class Success(
        val latencyMs: Long,
        val ips: List<String>,
        val protocol: String? = null,
    ) : DohProbeResult()

    data class Failure(val latencyMs: Long, val message: String) : DohProbeResult()
}

interface DohService {

    @Headers("Accept: application/dns-json")
    @GET("/dns-query")
    fun query(
        @Query("name") name: String?,
        @Query("type") type: String = "A"
    ): Call<CloudFlareDNSResponse>

    @Headers("Accept: application/dns-json")
    @GET
    fun queryUrl(
        @Url url: String,
        @Query("name") name: String?,
        @Query("type") type: String = "A"
    ): Call<CloudFlareDNSResponse>

    @Headers("Accept: application/dns-message")
    @GET
    fun queryDnsMessage(
        @Url url: String,
        @Query("dns") dns: String
    ): Call<ResponseBody>

    companion object {

        // DOH:DNS over HTTPS
        val CLOUDFLARE_DOH_POINT: String = "https://cloudflare-dns.com/dns-query"
        val DNSSB_DOH_POINT: String = "https://185.222.222.222/dns-query"
        val ALIDNS_DOH_POINT: String = "https://223.5.5.5/dns-query"

        private val serviceCache = ConcurrentHashMap<String, DohService>()

        private val gson: Gson by lazy { Gson() }

        private val pendingDohConnectionTrace = ThreadLocal<DohConnectionTrace?>()

        private val lastPreferredDohIpv4 = AtomicReference<String?>(null)

        private fun buildDohOkHttpClient(protocols: List<Protocol>): OkHttpClient =
            OkHttpClient.Builder()
                .protocols(protocols)
                .followSslRedirects(false)
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(3, TimeUnit.SECONDS)
                .callTimeout(3500, TimeUnit.MILLISECONDS)
                .dns(DohCloudflareConnection.okHttpDns)
                .eventListener(object : EventListener() {
                    override fun connectionAcquired(call: OkHttpCall, connection: Connection) {
                        // DoH 请求均为同步 execute()，监听回调在当前查询线程上执行。
                        val trace = pendingDohConnectionTrace.get() ?: return
                        trace.connectedIpv4 = runCatching {
                            (connection.route().socketAddress.address as? Inet4Address)?.hostAddress
                        }.getOrNull()
                    }
                })
                .build()

        private val dohClientHttp1: OkHttpClient by lazy {
            buildDohOkHttpClient(Collections.singletonList(Protocol.HTTP_1_1))
        }

        private val dohClientHttp2: OkHttpClient by lazy {
            buildDohOkHttpClient(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
        }

        private fun evictDohConnectionsIfPreferredChanged() {
            val preferred = CfPreferredEdgeStore.activeIpv4OrNull()
                ?.takeIf { CloudflareIpv4Ranges.isCloudflareIpv4(it) }
            val previous = lastPreferredDohIpv4.getAndSet(preferred)
            if (previous != preferred) {
                runCatching { dohClientHttp1.connectionPool.evictAll() }
                runCatching { dohClientHttp2.connectionPool.evictAll() }
            }
        }

        private val dynamicServiceHttp1: DohService by lazy {
            Retrofit.Builder()
                .baseUrl("https://cloudflare-dns.com/")
                .addConverterFactory(GsonConverterFactory.create(gson))
                .client(dohClientHttp1)
                .build()
                .create(DohService::class.java)
        }

        private val dynamicServiceHttp2: DohService by lazy {
            Retrofit.Builder()
                .baseUrl("https://cloudflare-dns.com/")
                .addConverterFactory(GsonConverterFactory.create(gson))
                .client(dohClientHttp2)
                .build()
                .create(DohService::class.java)
        }

        private val dohCronetExecutor: ExecutorService by lazy {
            Executors.newCachedThreadPool { r ->
                Thread(r, "doh-cronet").apply { isDaemon = true }
            }
        }

        private val dohCronetShutdownExecutor: ExecutorService by lazy {
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "doh-cronet-shutdown").apply { isDaemon = true }
            }
        }

        private val DEFAULT_QUIC_DOH_HOSTS = listOf(
            "185.222.222.222",
            "dns.google",
            "cloudflare-dns.com",
            "dns.quad9.net",
        )

        internal fun buildDohCronetExperimentalOptions(
            pinnedHost: String?,
            pinnedIpv4: String?,
        ): String {
            val hasPin = !pinnedHost.isNullOrBlank() && !pinnedIpv4.isNullOrBlank()
            return buildString {
                append('{')
                if (hasPin) {
                    append("\"HostResolverRules\":{\"host_resolver_rules\":\"MAP ")
                    append(pinnedHost)
                    append(' ')
                    append(pinnedIpv4)
                    append("\"},")
                }
                append("\"QUIC\":{")
                append("\"initial_delay_for_broken_alternative_service_seconds\":1,")
                append("\"store_server_configs_in_properties\":true,")
                append("\"max_server_configs_stored_in_properties\":16")
                append("}}")
            }
        }

        @Suppress("DEPRECATION")
        private fun buildDohCronetEngine(
            context: android.content.Context,
            pinnedHost: String?,
            pinnedIpv4: String?,
            storageDir: File?,
        ): CronetEngine? {
            val hasPin = !pinnedHost.isNullOrBlank() && !pinnedIpv4.isNullOrBlank()
            return runCatching {
                val experimentalOptions = buildDohCronetExperimentalOptions(pinnedHost, pinnedIpv4)
                val builder = org.chromium.net.ExperimentalCronetEngine.Builder(context)
                    .enableQuic(true)
                    .enableHttp2(true)
                    .setExperimentalOptions(experimentalOptions)
                if (storageDir != null && storageDir.isDirectory) {
                    builder.setStoragePath(storageDir.absolutePath)
                }
                if (hasPin) {
                    builder.addQuicHint(pinnedHost, 443, 443)
                } else {
                    for (host in DEFAULT_QUIC_DOH_HOSTS) {
                        builder.addQuicHint(host, 443, 443)
                    }
                }
                builder.build()
            }.getOrNull()
        }

        private val dohCronetPool: DohCronetEnginePool by lazy {
            DohCronetEnginePool(
                engineFactory = { pinnedHost, pinnedIpv4, storageDir ->
                    val rawContext = Shaft.getContext() ?: return@DohCronetEnginePool null
                    val context = rawContext.applicationContext ?: rawContext
                    buildDohCronetEngine(context, pinnedHost, pinnedIpv4, storageDir)
                },
                storageAllocator = object : DohCronetEnginePool.StorageAllocator {
                    private val delegateRef = AtomicReference<DohCronetStorageAllocator?>(null)

                    private fun delegate(): DohCronetStorageAllocator? {
                        delegateRef.get()?.let { return it }
                        val rawContext = Shaft.getContext() ?: return null
                        val context = rawContext.applicationContext ?: rawContext
                        val created = DohCronetStorageAllocator(context.cacheDir)
                        return if (delegateRef.compareAndSet(null, created)) created else delegateRef.get()
                    }

                    override fun allocateDefault(): File? = delegate()?.allocateDefault()

                    override fun allocatePinned(): File? = delegate()?.allocatePinned()

                    override fun releasePinned(dir: File?) {
                        delegate()?.releasePinned(dir)
                    }
                },
                shutdownExecutor = { task -> dohCronetShutdownExecutor.execute(task) },
            )
        }

        private fun acquireDohCronetEngine(
            pinnedHost: String? = null,
            pinnedIpv4: String? = null,
        ): DohCronetEnginePool.ManagedEngine? = dohCronetPool.acquire(pinnedHost, pinnedIpv4)

        operator fun invoke(point: String): DohService = serviceCache.getOrPut(point) {
            Retrofit.Builder()
                .baseUrl(point)
                .addConverterFactory(GsonConverterFactory.create(gson))
                .client(dohClientHttp1)
                .build()
                .create(DohService::class.java)
        }

        @JvmStatic
        @JvmOverloads
        fun queryEndpoint(
            endpointUrl: String,
            name: String?,
            type: String = "A",
        ): Call<CloudFlareDNSResponse> = dynamicServiceHttp1.queryUrl(endpointUrl.trim(), name, type)

        @JvmStatic
        fun queryEndpointWire(
            endpointUrl: String,
            hostname: String,
        ): Call<ResponseBody> {
            val dnsParam = DnsWireCodec.encodeAQueryBase64Url(hostname)
            return dynamicServiceHttp1.queryDnsMessage(endpointUrl.trim(), dnsParam)
        }

        private val PROTOCOL_FALLBACK_HTTP_CODES = setOf(400, 404, 405, 406, 415, 422, 501)
        private const val ENDPOINT_BUDGET_MS = 3500L
        internal const val MAX_DOH_RESPONSE_BYTES = 256 * 1024

        internal fun normalizeProtocolLabel(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val lower = raw.trim().lowercase(Locale.ROOT)
            return when {
                lower == "unknown" -> null
                lower == "h3" || lower.startsWith("h3-") || lower.startsWith("quic") -> "http/3"
                lower == "h2" || lower == "http/2" -> "http/2"
                lower == "http/1.1" || lower == "http/1.0" -> "http/1.1"
                else -> lower
            }
        }

        internal const val PATH_CACHE_TTL_MS = 5 * 60 * 1000L
        internal const val CONSECUTIVE_ALL_FAILED_THRESHOLD = 3

        private val globalPathSelector = DohPathSelector()

        @JvmStatic
        fun resetPathSelection() {
            globalPathSelector.reset()
        }

        @JvmStatic
        fun isTimeoutError(t: Throwable?): Boolean {
            var cur = t
            var depth = 0
            while (cur != null && depth < 8) {
                if (cur is SocketTimeoutException || cur is java.util.concurrent.TimeoutException) {
                    return true
                }
                if (cur is org.chromium.net.NetworkException) {
                    val isCronetTimeout = cur.errorCode == org.chromium.net.NetworkException.ERROR_TIMED_OUT ||
                        cur.errorCode == org.chromium.net.NetworkException.ERROR_CONNECTION_TIMED_OUT
                    if (isCronetTimeout) {
                        return true
                    }
                }
                val msg = cur.message?.lowercase(Locale.ROOT)
                if (cur is InterruptedIOException && msg != null && ("timeout" in msg || "timed out" in msg)) {
                    return true
                }
                if (msg != null && ("err_timed_out" in msg || "err_connection_timed_out" in msg || "timed out" in msg)) {
                    return true
                }
                cur = cur.cause
                depth++
            }
            return false
        }

        /**
         * 按当前生效的 ALPN 优先级顺序（叠加 5 分钟成功路径记忆与连续失败熔断）查询指定域名的 A 记录。
         * 优先尝试 `application/dns-json`，仅在服务端已连通但格式/协议不兼容时回退到
         * RFC 8484 `application/dns-message`（GET ?dns=）。
         */
        @JvmStatic
        @JvmOverloads
        fun queryARecordsBlocking(
            endpointUrl: String,
            hostname: String,
            alpnOrder: List<DohAlpnProtocol>,
            h3TimeoutMs: Int,
            usePathSelection: Boolean = true,
        ): List<String> = queryARecordsWithProtocolBlocking(
            endpointUrl = endpointUrl,
            hostname = hostname,
            alpnOrder = alpnOrder,
            h3TimeoutMs = h3TimeoutMs,
            usePathSelection = usePathSelection,
        ).ips

        @JvmStatic
        @JvmOverloads
        fun queryARecordsWithProtocolBlocking(
            endpointUrl: String,
            hostname: String,
            alpnOrder: List<DohAlpnProtocol>,
            h3TimeoutMs: Int,
            usePathSelection: Boolean = true,
        ): DohQueryResult {
            val configuredOrder = alpnOrder.ifEmpty { DohEndpointConfig.DEFAULT_ALPN_ORDER }
            val pathGeneration = globalPathSelector.currentGeneration()
            val attemptOrder = if (usePathSelection) {
                globalPathSelector.selectAttemptOrder(endpointUrl, configuredOrder)
            } else {
                configuredOrder
            }
            val normalizedH3TimeoutMs = DohEndpointConfig.normalizeH3TimeoutMs(h3TimeoutMs)
            return executeAttemptOrder(
                attemptOrder = attemptOrder,
                allowedProtocols = configuredOrder,
                onSuccess = { result, matchedProto ->
                    if (usePathSelection) {
                        globalPathSelector.recordSuccess(
                            endpointUrl = endpointUrl,
                            negotiatedProtocol = result.negotiatedProtocol,
                            attemptedProtocol = matchedProto,
                            expectedGeneration = pathGeneration,
                        )
                    }
                },
                onAllFailed = {
                    if (usePathSelection) {
                        globalPathSelector.recordAllFailed(endpointUrl, expectedGeneration = pathGeneration)
                    }
                },
            ) { alpn ->
                when (alpn) {
                    DohAlpnProtocol.HTTP_1_1 -> queryViaRetrofitBlocking(dynamicServiceHttp1, endpointUrl, hostname)
                    DohAlpnProtocol.HTTP_2 -> queryViaRetrofitBlocking(dynamicServiceHttp2, endpointUrl, hostname)
                    DohAlpnProtocol.HTTP_3 -> queryViaCronetBlocking(endpointUrl, hostname, normalizedH3TimeoutMs)
                }
            }
        }

        internal inline fun executeAttemptOrder(
            attemptOrder: List<DohAlpnProtocol>,
            allowedProtocols: List<DohAlpnProtocol> = attemptOrder,
            onSuccess: (DohQueryResult, DohAlpnProtocol) -> Unit = { _, _ -> },
            onAllFailed: () -> Unit = {},
            executor: (DohAlpnProtocol) -> DohQueryResult,
        ): DohQueryResult {
            var lastError: Throwable? = null
            var rejectionError: Throwable? = null
            var fallbackCandidate: DohQueryResult? = null
            var fallbackProto: DohAlpnProtocol? = null
            var lastEmptyResult: DohQueryResult? = null
            var allAttemptsTimedOut = attemptOrder.isNotEmpty()

            for ((index, alpn) in attemptOrder.withIndex()) {
                if (Thread.currentThread().isInterrupted) {
                    throw InterruptedIOException("DoH query interrupted")
                }
                if (fallbackCandidate != null && fallbackProto == alpn) {
                    onSuccess(fallbackCandidate, alpn)
                    return fallbackCandidate
                }
                try {
                    val result = executor(alpn)
                    if (result.ips.isNotEmpty()) {
                        val actualProto = DohAlpnProtocol.fromId(result.negotiatedProtocol)
                        if (actualProto == null || actualProto !in allowedProtocols) {
                            val negotiated = result.negotiatedProtocol ?: "unknown"
                            throw IOException("DoH negotiated an unselected protocol: $negotiated")
                        }
                        if (actualProto == alpn) {
                            onSuccess(result, alpn)
                            return result
                        }
                        val existingIdx = fallbackProto?.let { attemptOrder.indexOf(it) } ?: Int.MAX_VALUE
                        val actualIdx = attemptOrder.indexOf(actualProto).let { if (it >= 0) it else Int.MAX_VALUE }
                        if (fallbackCandidate == null || actualIdx < existingIdx) {
                            fallbackCandidate = result
                            fallbackProto = actualProto
                        }
                        if (actualIdx <= index || index == attemptOrder.lastIndex) {
                            onSuccess(result, actualProto)
                            return result
                        }
                    } else {
                        allAttemptsTimedOut = false
                        lastEmptyResult = result
                    }
                } catch (t: Throwable) {
                    if (t is Error && t !is LinkageError) {
                        throw t
                    }
                    if (Thread.currentThread().isInterrupted) {
                        throw t
                    }
                    if (!isTimeoutError(t)) {
                        allAttemptsTimedOut = false
                    }
                    if (DohCloudflareConnection.isCloudflareDohIpRejection(t)) {
                        rejectionError = t
                    }
                    lastError = t
                }
            }

            if (Thread.currentThread().isInterrupted) {
                throw lastError ?: InterruptedIOException("DoH query interrupted")
            }

            if (fallbackCandidate != null && fallbackProto != null) {
                onSuccess(fallbackCandidate, fallbackProto)
                return fallbackCandidate
            }

            onAllFailed()
            if (rejectionError != null) {
                throw rejectionError
            }
            if (lastError != null) {
                if (allAttemptsTimedOut) {
                    throw (lastError as? DohAllTimedOutException ?: DohAllTimedOutException(lastError))
                }
                throw lastError
            }
            return lastEmptyResult ?: DohQueryResult(emptyList(), null)
        }

        internal fun verifyCloudflareConnectedIp(endpointUrl: String, connectedIpv4: String?) {
            if (DohCloudflareConnection.isCloudflareDohEndpoint(endpointUrl) &&
                !CloudflareIpv4Ranges.isCloudflareIpv4(connectedIpv4)
            ) {
                throw CloudflareDohIpRejectedException(
                    "Connected IP ${connectedIpv4 ?: "unresolved"} is not a Cloudflare IPv4"
                )
            }
        }

        private fun queryViaRetrofitBlocking(
            service: DohService,
            endpointUrl: String,
            hostname: String,
        ): DohQueryResult {
            val trimmedUrl = endpointUrl.trim()
            if (DohCloudflareConnection.isCloudflareDohEndpoint(trimmedUrl)) {
                evictDohConnectionsIfPreferredChanged()
            }
            val connectionTrace = DohConnectionTrace()
            pendingDohConnectionTrace.set(connectionTrace)
            try {
                val result = executeRetrofitQueryWithFallback(
                    service = service,
                    trimmedUrl = trimmedUrl,
                    hostname = hostname,
                    connectionTrace = connectionTrace,
                )
                verifyCloudflareConnectedIp(trimmedUrl, result.connectedIpv4)
                return result
            } finally {
                pendingDohConnectionTrace.remove()
            }
        }

        private fun executeRetrofitQueryWithFallback(
            service: DohService,
            trimmedUrl: String,
            hostname: String,
            connectionTrace: DohConnectionTrace,
        ): DohQueryResult {
            val deadline = SystemClock.elapsedRealtime() + ENDPOINT_BUDGET_MS
            var shouldFallbackToWire = false
            var jsonError: Throwable? = null
            var negotiatedProtocol: String? = null

            try {
                val response = service.queryUrl(trimmedUrl, hostname, "A").execute()
                negotiatedProtocol = normalizeProtocolLabel(response.raw().protocol.toString())
                if (response.isSuccessful) {
                    val ips = extractIpv4s(response.body())
                    if (ips.isNotEmpty()) {
                        return DohQueryResult(ips, negotiatedProtocol, connectionTrace.connectedIpv4)
                    }
                    shouldFallbackToWire = true
                } else if (response.code() in PROTOCOL_FALLBACK_HTTP_CODES) {
                    shouldFallbackToWire = true
                } else {
                    throw IllegalStateException("HTTP ${response.code()}")
                }
            } catch (e: JsonParseException) {
                shouldFallbackToWire = true
                jsonError = e
            } catch (e: MalformedJsonException) {
                shouldFallbackToWire = true
                jsonError = e
            } catch (e: java.io.EOFException) {
                shouldFallbackToWire = true
                jsonError = e
            }

            val remainingMs = deadline - SystemClock.elapsedRealtime()
            if (!shouldFallbackToWire || remainingMs < 300L) {
                if (jsonError != null) throw jsonError
                return DohQueryResult(emptyList(), negotiatedProtocol, connectionTrace.connectedIpv4)
            }
            if (Thread.currentThread().isInterrupted) {
                throw InterruptedIOException("DoH query interrupted")
            }

            connectionTrace.connectedIpv4 = null
            val dnsParam = DnsWireCodec.encodeAQueryBase64Url(hostname)
            val wireCall = service.queryDnsMessage(trimmedUrl, dnsParam)
            wireCall.timeout().timeout(remainingMs, TimeUnit.MILLISECONDS)
            val wireResponse = wireCall.execute()
            val wireProtocol = normalizeProtocolLabel(wireResponse.raw().protocol.toString())
            if (!wireResponse.isSuccessful) {
                throw IllegalStateException("HTTP ${wireResponse.code()}")
            }
            val bytes = wireResponse.body()?.use { it.bytes() } ?: ByteArray(0)
            return DohQueryResult(DnsWireCodec.decodeARecords(bytes), wireProtocol, connectionTrace.connectedIpv4)
        }

        private fun queryViaCronetBlocking(
            endpointUrl: String,
            hostname: String,
            h3TimeoutMs: Int = DohEndpointConfig.DEFAULT_H3_TIMEOUT_MS,
        ): DohQueryResult {
            val baseHttpUrl = endpointUrl.trim().toHttpUrlOrNull()
                ?: throw IllegalArgumentException("Invalid DoH URL: $endpointUrl")
            val isCloudflareHost = DohCloudflareConnection.isCloudflareDohHost(baseHttpUrl.host)
            val pinnedIpv4 = if (isCloudflareHost) {
                DohCloudflareConnection.resolveIpv4s(baseHttpUrl.host)
                    .firstOrNull()
                    ?.hostAddress
                    ?: throw CloudflareDohIpRejectedException(
                        "No Cloudflare IPv4 address resolved for ${baseHttpUrl.host}"
                    )
            } else {
                null
            }
            val managedEngine = acquireDohCronetEngine(
                pinnedHost = if (isCloudflareHost) DohCloudflareConnection.CLOUDFLARE_DOH_HOST else null,
                pinnedIpv4 = pinnedIpv4,
            ) ?: throw IllegalStateException("Cronet engine unavailable")

            try {
                val deadline = SystemClock.elapsedRealtime() + DohEndpointConfig.normalizeH3TimeoutMs(h3TimeoutMs).toLong()
                var shouldFallbackToWire = false
                var jsonError: Throwable? = null
                var negotiatedProtocol: String? = null

                val jsonUrl = baseHttpUrl.newBuilder()
                    .addQueryParameter("name", hostname)
                    .addQueryParameter("type", "A")
                    .build()
                    .toString()

                try {
                    val jsonResp = executeCronetGetBlocking(
                        engine = managedEngine.engine,
                        url = jsonUrl,
                        acceptHeader = "application/dns-json",
                        timeoutMs = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(300L),
                        onRequestStart = { managedEngine.retainHeld() },
                        onRequestTerminal = { managedEngine.release() },
                    )
                    negotiatedProtocol = normalizeProtocolLabel(jsonResp.negotiatedProtocol)
                    if (jsonResp.httpCode in 200..299) {
                        val bodyText = jsonResp.body.toString(Charsets.UTF_8)
                        val parsed = gson.fromJson(bodyText, CloudFlareDNSResponse::class.java)
                        val ips = extractIpv4s(parsed)
                        if (ips.isNotEmpty()) {
                            return DohQueryResult(ips, negotiatedProtocol, pinnedIpv4)
                        }
                        shouldFallbackToWire = true
                    } else if (jsonResp.httpCode in PROTOCOL_FALLBACK_HTTP_CODES) {
                        shouldFallbackToWire = true
                    } else {
                        throw IllegalStateException("HTTP ${jsonResp.httpCode}")
                    }
                } catch (e: JsonParseException) {
                    shouldFallbackToWire = true
                    jsonError = e
                } catch (e: MalformedJsonException) {
                    shouldFallbackToWire = true
                    jsonError = e
                } catch (e: java.io.EOFException) {
                    shouldFallbackToWire = true
                    jsonError = e
                }

                val remainingMs = deadline - SystemClock.elapsedRealtime()
                if (!shouldFallbackToWire || remainingMs < 300L) {
                    if (jsonError != null) throw jsonError
                    return DohQueryResult(emptyList(), negotiatedProtocol, pinnedIpv4)
                }

                val dnsParam = DnsWireCodec.encodeAQueryBase64Url(hostname)
                val wireUrl = baseHttpUrl.newBuilder()
                    .addQueryParameter("dns", dnsParam)
                    .build()
                    .toString()
                val wireResp = executeCronetGetBlocking(
                    engine = managedEngine.engine,
                    url = wireUrl,
                    acceptHeader = "application/dns-message",
                    timeoutMs = remainingMs,
                    onRequestStart = { managedEngine.retainHeld() },
                    onRequestTerminal = { managedEngine.release() },
                )
                val wireProtocol = normalizeProtocolLabel(wireResp.negotiatedProtocol)
                if (wireResp.httpCode !in 200..299) {
                    throw IllegalStateException("HTTP ${wireResp.httpCode}")
                }
                return DohQueryResult(DnsWireCodec.decodeARecords(wireResp.body), wireProtocol, pinnedIpv4)
            } finally {
                managedEngine.release()
            }
        }

        internal class CronetGetResponse(
            val httpCode: Int,
            val negotiatedProtocol: String?,
            val body: ByteArray,
        )

        internal fun executeCronetGetBlocking(
            engine: CronetEngine,
            url: String,
            acceptHeader: String,
            timeoutMs: Long,
            onRequestStart: () -> Unit = {},
            onRequestTerminal: () -> Unit = {},
        ): CronetGetResponse {
            val latch = CountDownLatch(1)
            val infoRef = AtomicReference<UrlResponseInfo?>(null)
            val failureRef = AtomicReference<Throwable?>(null)
            val bufferOut = ByteArrayOutputStream()
            val terminalNotified = AtomicBoolean(false)

            fun notifyTerminalOnce() {
                if (terminalNotified.compareAndSet(false, true)) {
                    onRequestTerminal()
                }
            }

            val request = engine.newUrlRequestBuilder(
                url,
                object : UrlRequest.Callback() {
                    override fun onRedirectReceived(
                        req: UrlRequest,
                        info: UrlResponseInfo,
                        newLocationUrl: String,
                    ) {
                        infoRef.compareAndSet(null, info)
                        failureRef.compareAndSet(
                            null,
                            IOException("HTTP ${info.httpStatusCode} redirect not followed"),
                        )
                        req.cancel()
                    }

                    override fun onResponseStarted(req: UrlRequest, info: UrlResponseInfo) {
                        infoRef.compareAndSet(null, info)
                        req.read(ByteBuffer.allocateDirect(8192))
                    }

                    override fun onReadCompleted(
                        req: UrlRequest,
                        info: UrlResponseInfo,
                        byteBuffer: ByteBuffer,
                    ) {
                        byteBuffer.flip()
                        val remaining = byteBuffer.remaining()
                        if (remaining > 0) {
                            if (bufferOut.size() + remaining > MAX_DOH_RESPONSE_BYTES) {
                                failureRef.compareAndSet(
                                    null,
                                    IOException("DoH response exceeds $MAX_DOH_RESPONSE_BYTES bytes"),
                                )
                                req.cancel()
                                return
                            }
                            val chunk = ByteArray(remaining)
                            byteBuffer.get(chunk)
                            bufferOut.write(chunk)
                        }
                        byteBuffer.clear()
                        req.read(byteBuffer)
                    }

                    override fun onSucceeded(req: UrlRequest, info: UrlResponseInfo) {
                        infoRef.compareAndSet(null, info)
                        latch.countDown()
                        notifyTerminalOnce()
                    }

                    override fun onFailed(
                        req: UrlRequest,
                        info: UrlResponseInfo?,
                        error: CronetException,
                    ) {
                        if (info != null) infoRef.compareAndSet(null, info)
                        failureRef.compareAndSet(null, error)
                        latch.countDown()
                        notifyTerminalOnce()
                    }

                    override fun onCanceled(req: UrlRequest, info: UrlResponseInfo?) {
                        if (info != null) infoRef.compareAndSet(null, info)
                        failureRef.compareAndSet(null, IOException("DoH Cronet request cancelled"))
                        latch.countDown()
                        notifyTerminalOnce()
                    }
                },
                dohCronetExecutor,
            )
                .setHttpMethod("GET")
                .addHeader("Accept", acceptHeader)
                .build()

            onRequestStart()
            try {
                request.start()
            } catch (t: Throwable) {
                notifyTerminalOnce()
                throw t
            }
            val completed = try {
                latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                request.cancel()
                Thread.currentThread().interrupt()
                throw InterruptedIOException("DoH Cronet request interrupted").apply { initCause(e) }
            }
            if (!completed) {
                request.cancel()
                throw SocketTimeoutException("DoH Cronet timeout after ${timeoutMs}ms")
            }

            val err = failureRef.get()
            if (err != null) {
                if (err is IOException) throw err
                throw IOException(err.message ?: err.javaClass.simpleName, err)
            }
            val info = infoRef.get() ?: throw IOException("DoH Cronet request completed without response")
            return CronetGetResponse(
                httpCode = info.httpStatusCode,
                negotiatedProtocol = info.negotiatedProtocol,
                body = bufferOut.toByteArray(),
            )
        }

        @JvmStatic
        @JvmOverloads
        fun probeEndpointBlocking(
            endpointUrl: String,
            hostname: String = "app-api.pixiv.net",
            alpnOrder: List<DohAlpnProtocol>,
            h3TimeoutMs: Int,
            usePathSelection: Boolean = true,
        ): DohProbeResult {
            val started = SystemClock.elapsedRealtime()
            return try {
                val result = queryARecordsWithProtocolBlocking(
                    endpointUrl = endpointUrl,
                    hostname = hostname,
                    alpnOrder = alpnOrder,
                    h3TimeoutMs = h3TimeoutMs,
                    usePathSelection = usePathSelection,
                )
                val elapsed = (SystemClock.elapsedRealtime() - started).coerceAtLeast(1L)
                if (result.ips.isEmpty()) {
                    DohProbeResult.Failure(elapsed, "Empty A record")
                } else {
                    DohProbeResult.Success(elapsed, result.ips, result.negotiatedProtocol)
                }
            } catch (t: Throwable) {
                val elapsed = (SystemClock.elapsedRealtime() - started).coerceAtLeast(1L)
                val msg = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                DohProbeResult.Failure(elapsed, msg)
            }
        }

        private fun extractIpv4s(body: CloudFlareDNSResponse?): List<String> {
            val answers = body?.Answer.orEmpty()
            return answers
                .asSequence()
                .filter { it.type == 1 }
                .mapNotNull { answer ->
                    answer.data?.trim()?.takeIf { CloudflareIpv4Ranges.isIpv4Literal(it) }
                }
                .distinct()
                .toList()
        }
    }
}
