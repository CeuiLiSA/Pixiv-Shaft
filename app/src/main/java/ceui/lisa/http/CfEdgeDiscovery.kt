package ceui.lisa.http

import android.content.Context
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.Network
import android.os.Build
import android.os.CancellationSignal
import androidx.annotation.RequiresApi
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ceui.lisa.activities.Shaft
import ceui.pixiv.download.ImageRangeRequestTiming
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.tencent.mmkv.MMKV
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import timber.log.Timber

internal object TechnicalEdgeProbe

/** Cold-start measurements only. The stored candidates are never read by a production router. */
@Singleton
class CfEdgeDiscovery @Inject constructor(@ApplicationContext private val context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val apiSucceeded = MutableStateFlow(false)
    private val inFlight = AtomicInteger()
    private var started = false
    private var automaticDisabledForSession = false
    private var automaticJob: Job? = null
    private var manualJob: Job? = null
    private val _report = MutableStateFlow("")
    val report = _report.asStateFlow()

    fun currentReport(): String = _report.value.ifBlank {
        val records = runCatching {
            Gson().fromJson(MMKV.defaultMMKV()?.decodeString(STORE_KEY), Array<ImageMeasurement>::class.java)
        }.getOrNull()
        if (records.isNullOrEmpty()) "暂无探测记录。" else formatMeasurements(records.toList())
    }

    fun runNow(owner: LifecycleOwner) {
        if (manualJob?.isActive == true) return
        if (!discoveryEnabled()) {
            _report.value = "请先开启直连，并清空手动优选域名或 IP。"
            return
        }
        val network = connectivity?.activeNetwork
        if (network == null) {
            _report.value = "当前没有可用网络。"
            return
        }
        automaticDisabledForSession = true
        val previous = automaticJob
        previous?.cancel()
        manualJob = owner.lifecycleScope.launch {
            try {
                previous?.join()
                val result = scanWhileIdle(network, force = true)
                if (result == null) appendReport("探测已停止，网络或设置发生变化。")
                else saveResult(result)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                appendReport("探测未完成。请查看 CfEdgeDiscovery 日志。")
                Timber.tag(TAG).d(failure, "Manual edge discovery failed")
            }
        }
    }

    fun clearMeasurements() {
        automaticJob?.cancel()
        manualJob?.cancel()
        automaticDisabledForSession = true
        MMKV.defaultMMKV()?.removeValueForKey(STORE_KEY)
        _report.value = "已停止探测并清除记录。"
    }

    private fun appendReport(line: String) {
        _report.value += "\n$line"
    }

    private fun saveResult(result: List<ImageMeasurement>) {
        if (result.isNotEmpty() && discoveryEnabled()) {
            MMKV.defaultMMKV()?.encode(STORE_KEY, Gson().toJson(result))
            appendReport("已保存 ${result.size} 条测速结果。")
        }
        Timber.tag(TAG).i("Candidate measurements (%d): %s", result.size, result)
    }

    private fun formatMeasurements(result: List<ImageMeasurement>): String =
        result.joinToString("\n") { "${it.ip} · ${it.protocol} · ${it.bytesPerSecond / 1024} KiB/s · 首包 ${it.imageTtfbMs} ms" }

    fun track(builder: OkHttpClient.Builder, pixivApi: Boolean) {
        builder.eventListenerFactory {
            object : EventListener() {
                override fun callStart(call: Call) {
                    inFlight.incrementAndGet()
                }

                override fun callEnd(call: Call) {
                    inFlight.decrementAndGet()
                }

                override fun callFailed(call: Call, ioe: IOException) {
                    inFlight.decrementAndGet()
                }

                override fun requestHeadersEnd(call: Call, request: Request) {
                    if (!pixivApi) ImageRangeRequestTiming.LISTENER.requestHeadersEnd(call, request)
                }
            }
        }
        if (pixivApi) {
            builder.addInterceptor { chain ->
                val request = chain.request()
                chain.proceed(request).also {
                    if (request.url.host == "app-api.pixiv.net" && it.isSuccessful) apiSucceeded.value = true
                }
            }
        }
    }

    fun onHomeSettled(owner: LifecycleOwner) {
        if (started || automaticDisabledForSession || !discoveryEnabled()) return
        started = true
        automaticJob = owner.lifecycleScope.launch {
            var completed = false
            try {
                owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    apiSucceeded.first { it }
                    while (!completed && discoveryEnabled()) {
                        delay(IDLE_CHECK_MS)
                        if (!discoveryEnabled()) break
                        if (isBusy()) continue
                        val network = connectivity?.activeNetwork ?: continue
                        val result = scanWhileIdle(network) ?: continue
                        saveResult(result)
                        completed = true
                    }
                }
            } finally {
                if (!completed) started = false
            }
        }
    }

    private fun isBusy(): Boolean =
        inFlight.get() != 0 || CronetInterceptor.hasActiveRequests()

    private fun discoveryEnabled(): Boolean =
        Shaft.sSettings?.isDirectConnect == true && CfPreferredEdgeStore.DefaultBackend.loadConfigured().isBlank()

    private suspend fun scanWhileIdle(network: Network, force: Boolean = false): List<ImageMeasurement>? = coroutineScope {
        val scan = async { scan(network) }
        val watcher = launch {
            while (scan.isActive) {
                delay(IDLE_CHECK_MS)
                if ((!force && isBusy()) || connectivity?.activeNetwork != network || !discoveryEnabled()) scan.cancel()
            }
        }
        try {
            scan.join()
            if (scan.isCancelled || connectivity?.activeNetwork != network || !discoveryEnabled()) null else scan.await()
        } finally {
            watcher.cancelAndJoin()
        }
    }

    private suspend fun scan(network: Network): List<ImageMeasurement> {
        _report.value = "正在通过系统 DNS 查找 Cloudflare IPv4 地址…"
        val alpnMode = CronetAlpnMode.fromId(Shaft.sSettings?.cronetAlpnMode)
        val sourcesByIp = coroutineScope {
            SEED_HOSTS.map { host ->
                async {
                    withTimeoutOrNull(DNS_TIMEOUT_MS) { resolveSystem(network, host) }.orEmpty()
                        .filterIsInstance<Inet4Address>()
                        .mapNotNull { it.hostAddress }
                        .filter(CloudflareIpv4Ranges::isCloudflareIpv4)
                        .distinct()
                        .map { ip -> ip to host }
                }
            }.awaitAll().flatten().groupBy({ it.first }, { it.second })
        }
        val addresses = sourcesByIp.keys
        Timber.tag(TAG).d("System DNS produced %d Cloudflare IPv4 candidates", addresses.size)
        appendReport("找到 ${addresses.size} 个地址，正在并行探测响应…")
        val traceSlots = Semaphore(TRACE_CONCURRENCY)
        val traceResults = coroutineScope {
            addresses.map { ip ->
                async {
                    traceSlots.withPermit {
                        val times = List(TRACE_ATTEMPTS) { index ->
                            traceResponseMs(ip, alpnMode, index + 1, sourcesByIp.getValue(ip))
                        }.filterNotNull()
                        traceMeasurement(ip, times)
                    }
                }
            }.awaitAll().filterNotNull()
        }
        val ranked = rankTraceCandidates(traceResults)
        val selected = ranked.take(IMAGE_CANDIDATE_LIMIT)
        Timber.tag(TAG).i("Trace shortlist (%d): %s", selected.size, selected)
        appendReport("响应探测完成，${traceResults.size} 个地址通过，${selected.size} 个入围。")
        selected.forEach { appendReport("${it.ip} · 响应 ${it.responseMs} ms · 失败 ${it.failedAttempts} 次") }
        if (!ImageHostManager.isCloudflareEdgeMode()) {
            appendReport("当前图片源只测响应耗时。")
            return emptyList()
        }
        // Run these sequentially so the samples do not compete for bandwidth.
        return collectImageSamples(ranked) { trace ->
            appendReport("正在测试 ${trace.ip} 的单流收图速度…")
            val result = withTimeoutOrNull(IMAGE_TIMEOUT_MS) { measureImage(trace, alpnMode) }
            appendReport(if (result == null) "${trace.ip} · 未取得图片测速样本" else formatMeasurements(listOf(result)))
            if (result == null) Timber.tag(TAG).d("No image throughput sample for %s", trace.ip)
            result
        }
    }

    private suspend fun traceResponseMs(
        ip: String,
        mode: CronetAlpnMode,
        number: Int,
        dnsSources: List<String>,
    ): Long? = runInterruptible(Dispatchers.IO) {
        val attempt = try {
            CronetEdgeRouter.probeTraceWithCronet(context, ip, TRACE_URL, TRACE_TIMEOUT_MS, AtomicBoolean(), mode)
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Trace %s attempt=%d ALPN=%s: %s", ip, number, mode.id, e.message ?: e.javaClass.simpleName)
            return@runInterruptible null
        } catch (e: UnsatisfiedLinkError) {
            Timber.tag(TAG).d(e, "Trace %s attempt=%d ALPN=%s: Cronet native library unavailable", ip, number, mode.id)
            return@runInterruptible null
        }
        if (Thread.currentThread().isInterrupted) return@runInterruptible null
        val code = attempt.httpCode
        val success = code != null && code in 200..299
        val reason = when {
            success -> "ok"
            attempt.error == "timeout" -> "no response headers within ${TRACE_TIMEOUT_MS}ms"
            attempt.error != null -> attempt.error
            code != null -> "HTTP $code from trace endpoint ${attempt.traceResponseHeaders.orEmpty()}"
            else -> "no HTTP response"
        }
        Timber.tag(TAG).d(
            "Trace %s attempt=%d/%d ALPN=%s negotiated=%s http=%s elapsed=%dms dnsSources=%s result=%s",
            ip,
            number,
            TRACE_ATTEMPTS,
            mode.id,
            attempt.protocol ?: "-",
            code?.toString() ?: "-",
            attempt.elapsedMs,
            dnsSources.joinToString(","),
            reason,
        )
        attempt.elapsedMs.takeIf { success }
    }

    private suspend fun measureImage(trace: TraceMeasurement, mode: CronetAlpnMode): ImageMeasurement? {
        val router = CronetEdgeRouter.forImageMeasurement(context, trace.ip, mode)
        val client = OkHttpClient.Builder()
            .addInterceptor(CronetInterceptor(router))
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    throw UnknownHostException("Pinned Cronet measurement unavailable for $hostname")
            })
            .retryOnConnectionFailure(false)
            .callTimeout(IMAGE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
        return try {
            val start = System.nanoTime()
            val request = ImageProbeSample.request(ImageProbeSample.ILLUST_URL).newBuilder()
                .tag(TechnicalEdgeProbe::class.java, TechnicalEdgeProbe)
                .build()
            client.measure(request) { response ->
                val body = response.body?.takeIf { response.isSuccessful } ?: return@measure null
                val headersAt = System.nanoTime()
                val (bytes, _) = ImageProbeSample.readCapped(body.byteStream(), ImageProbeSample.MAX_BYTES)
                val transferNs = (System.nanoTime() - headersAt).coerceAtLeast(1)
                if (ImageProbeSample.imageMagic(bytes) == null) return@measure null
                ImageMeasurement(
                    trace.ip,
                    trace.responseMs,
                    trace.failedAttempts,
                    TimeUnit.NANOSECONDS.toMillis(headersAt - start),
                    bytes.size,
                    bytes.size * 1_000_000_000L / transferNs,
                    response.protocol.toString(),
                )
            }
        } finally {
            router.closeMeasurementEngine()
        }
    }

    private suspend fun <T> OkHttpClient.measure(request: Request, sample: (Response) -> T?): T? =
        suspendCancellableCoroutine { continuation ->
            val call = newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            IO_EXECUTOR.execute {
                if (!continuation.isActive) return@execute
                try {
                    val result = call.execute().use(sample)
                    continuation.resume(result)
                } catch (_: IOException) {
                    continuation.resume(null)
                } catch (failure: Exception) {
                    Timber.tag(TAG).w(failure, "Edge measurement failed")
                    continuation.resume(null)
                }
            }
        }

    private suspend fun resolveSystem(network: Network, host: String): List<InetAddress> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            resolveSystemA(network, host)
        } else {
            // Before API 29 the platform resolver has no per-query cancellation API.
            suspendCancellableCoroutine { continuation ->
                IO_EXECUTOR.execute {
                    if (!continuation.isActive) return@execute
                    val addresses = runCatching { network.getAllByName(host).toList() }.getOrDefault(emptyList())
                    continuation.resume(addresses)
                }
            }
        }

    @RequiresApi(Build.VERSION_CODES.Q)
    private suspend fun resolveSystemA(network: Network, host: String): List<InetAddress> =
        suspendCancellableCoroutine { continuation ->
            val signal = CancellationSignal()
            continuation.invokeOnCancellation { signal.cancel() }
            DnsResolver.getInstance().query(
                network,
                host,
                DnsResolver.TYPE_A,
                DnsResolver.FLAG_EMPTY,
                IO_EXECUTOR,
                signal,
                object : DnsResolver.Callback<List<InetAddress>> {
                    override fun onAnswer(answer: List<InetAddress>, rcode: Int) {
                        continuation.resume(if (rcode == 0) answer else emptyList())
                    }

                    override fun onError(error: DnsResolver.DnsException) {
                        continuation.resume(emptyList())
                    }
                },
            )
        }

    internal data class TraceMeasurement(val ip: String, val responseMs: Long, val failedAttempts: Int)

    private data class ImageMeasurement(
        @SerializedName("ip") val ip: String,
        @SerializedName("traceResponseMs") val traceResponseMs: Long,
        @SerializedName("traceFailedAttempts") val traceFailedAttempts: Int,
        @SerializedName("imageTtfbMs") val imageTtfbMs: Long,
        @SerializedName("bytes") val bytes: Int,
        @SerializedName("bytesPerSecond") val bytesPerSecond: Long,
        @SerializedName("protocol") val protocol: String,
    )

    companion object {
        private const val TAG = "CfEdgeDiscovery"
        private const val STORE_KEY = "cf_edge_discovery_measurements_v1"
        private const val IDLE_CHECK_MS = 200L
        private const val DNS_TIMEOUT_MS = 700L
        private const val TRACE_TIMEOUT_MS = 1_600L
        private const val IMAGE_TIMEOUT_MS = 8_000L
        private const val TRACE_ATTEMPTS = 2
        private const val TRACE_CONCURRENCY = 8
        private const val IMAGE_CANDIDATE_LIMIT = 5
        private val TRACE_URL = "https://speed.cloudflare.com/cdn-cgi/trace".toHttpUrl()
        private val IO_EXECUTOR = Dispatchers.IO.asExecutor()
        private val SEED_HOSTS = listOf(
            "www.visa.com", "dynadot.com", "www.shopify.com",
            "cloudflare.byoip.top", "speed.cloudflare.com", "www.wemod.com",
            "imgs.hcaptcha.com", "www.canva.com", "www.udemy.com",
            "www.shopify.com", "www.speedtest.net", "z.ainsource.com"
        )

        internal fun traceMeasurement(ip: String, successfulTimes: List<Long>): TraceMeasurement? =
            successfulTimes.takeIf { it.isNotEmpty() }?.let {
                TraceMeasurement(ip, it.average().toLong(), TRACE_ATTEMPTS - it.size)
            }

        internal fun rankTraceCandidates(results: List<TraceMeasurement>): List<TraceMeasurement> =
            results.sortedWith(compareBy({ it.failedAttempts }, { it.responseMs }, { it.ip }))

        internal suspend fun <T : Any> collectImageSamples(
            ranked: List<TraceMeasurement>,
            measure: suspend (TraceMeasurement) -> T?,
        ): List<T> = buildList {
            for (candidate in ranked) {
                measure(candidate)?.let(::add)
                if (size == IMAGE_CANDIDATE_LIMIT) break
            }
        }
    }
}
