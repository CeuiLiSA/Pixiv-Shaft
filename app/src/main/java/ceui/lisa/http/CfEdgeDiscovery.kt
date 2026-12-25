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
import java.io.FilterInputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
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

/** Compares direct-connect edge candidates with the active routes before publishing new selections. */
@Singleton
class CfEdgeDiscovery @Inject constructor(@ApplicationContext private val context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val apiSucceeded = MutableStateFlow(false)
    private val inFlight = AtomicInteger()
    private val generation = AtomicLong()
    private val storeLock = Any()
    private var started = false
    private var automaticDisabledForSession = false
    private var automaticJob: Job? = null
    private var manualJob: Job? = null
    private val _report = MutableStateFlow("")
    val report = _report.asStateFlow()

    fun currentReport(): String = _report.value.ifBlank {
        val routes = CfDiscoveredEdges.load()
        val records = runCatching {
            Gson().fromJson(MMKV.defaultMMKV()?.decodeString(STORE_KEY), Array<ImageMeasurement>::class.java)
        }.getOrNull()
        listOfNotNull(
            routes.apiIp?.let { "API / 网页 · $it · ${java.util.Date(routes.apiAtMs)}" },
            routes.imageIp?.let { "图片 · $it · ${java.util.Date(routes.imageAtMs)}" },
            records?.takeIf { it.isNotEmpty() }?.let { formatMeasurements(it.toList()) },
        ).joinToString("\n").ifBlank { "暂无探测记录。" }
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
        val expectedGeneration = generation.incrementAndGet()
        val previousAuto = automaticJob
        val previousManual = manualJob
        previousAuto?.cancel()
        previousManual?.cancel()
        manualJob = owner.lifecycleScope.launch {
            try {
                previousAuto?.join()
                previousManual?.join()
                withContext(Dispatchers.IO) {
                    val result = scanOnNetwork(network, automatic = false)
                    if (result == null) {
                        if (generation.get() == expectedGeneration) {
                            appendReport("探测已停止，网络或设置发生变化。")
                        }
                    } else {
                        saveResult(result, expectedGeneration)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (generation.get() == expectedGeneration) {
                    appendReport("探测未完成。请查看 CfEdgeDiscovery 日志。")
                }
                Timber.tag(TAG).d(failure, "Manual edge discovery failed")
            }
        }
    }

    fun clearMeasurements() {
        generation.incrementAndGet()
        automaticJob?.cancel()
        manualJob?.cancel()
        automaticDisabledForSession = true
        synchronized(storeLock) {
            MMKV.defaultMMKV()?.removeValueForKey(STORE_KEY)
            CfDiscoveredEdges.clear()
        }
        IO_EXECUTOR.execute { CronetInterceptor.syncEdgeSelection(true, true) }
        _report.value = "已停止探测并清除记录。"
    }

    private fun appendReport(line: String) {
        _report.update { "$it\n$line" }
    }

    private fun saveResult(result: ScanResult, expectedGeneration: Long) {
        if (generation.get() != expectedGeneration || !discoveryEnabled()) return
        val apiIp = result.apiIp?.takeIf {
            CloudflareIpv4Ranges.isCloudflareIpv4(it) && result.currentApiIp == CronetInterceptor.getActiveEdgeIp()
        }
        val imageIp = result.imageIp?.takeIf {
            CloudflareIpv4Ranges.isCloudflareIpv4(it) && ImageHostManager.isCloudflareEdgeMode() &&
                result.currentImageIp == CronetInterceptor.getActiveImageEdgeIp()
        }
        val now = System.currentTimeMillis()
        var saved = false
        var savedRoutes: CfDiscoveredEdges? = null
        synchronized(storeLock) {
            if (generation.get() != expectedGeneration || !discoveryEnabled()) return
            val previous = CfDiscoveredEdges.load()
            if (apiIp != null || imageIp != null) {
                val imageAlternates = if (imageIp != null) {
                    result.images.sortedBy { it.imageTotalMs }.map { it.ip }
                        .filter { it != imageIp && CloudflareIpv4Ranges.isCloudflareIpv4(it) }
                        .distinct().take(CfDiscoveredEdges.MAX_IMAGE_ALTERNATES)
                } else {
                    previous.imageAlternates
                }
                val record = CfDiscoveredEdges(
                    apiIp ?: previous.apiIp,
                    if (apiIp != null) now else previous.apiAtMs,
                    imageIp ?: previous.imageIp,
                    if (imageIp != null) now else previous.imageAtMs,
                    imageAlternates,
                )
                saved = CfDiscoveredEdges.save(record)
                if (saved) savedRoutes = record
            }
            if (result.images.isNotEmpty()) MMKV.defaultMMKV()?.encode(STORE_KEY, Gson().toJson(result.images))
        }
        if (generation.get() != expectedGeneration) return
        if (apiIp != null || imageIp != null) {
            if (saved) {
                CronetInterceptor.syncEdgeSelection(
                    apiIp != null && apiIp != result.currentApiIp,
                    imageIp != null && imageIp != result.currentImageIp,
                )
                apiIp?.let { appendReport("API / 网页 · 已记录 $it · 当前 ${CronetInterceptor.getActiveEdgeIp()}") }
                if (imageIp != null) {
                    val routes = savedRoutes ?: CfDiscoveredEdges.load()
                    appendReport("图片 · 分流 ${routes.activeImageIps.joinToString()}")
                    appendReport("原图掉速可跳转 ${routes.imageIps.joinToString()}")
                    Timber.tag(TAG).i(
                        "Image edges active=%s recoveryCandidates=%s",
                        routes.activeImageIps,
                        routes.imageIps,
                    )
                }
            } else {
                appendReport("边缘记录保存失败。")
            }
        }
        Timber.tag(TAG).i("Edge discovery result: %s", result)
    }

    private fun formatMeasurements(result: List<ImageMeasurement>): String =
        result.joinToString("\n") {
            val total = if (it.imageTotalMs > 0) " · 整图 ${it.imageTotalMs} ms" else ""
            "${it.ip} · ${it.protocol}$total · 首字节 ${it.imageTtfbMs} ms · ${it.bytesPerSecond / 1024} KiB/s"
        }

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

    fun onHomeLaidOut(owner: LifecycleOwner) {
        if (started || automaticDisabledForSession || !discoveryEnabled() || !needsRefresh()) return
        started = true
        automaticJob = owner.lifecycleScope.launch {
            var completed = false
            try {
                owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    apiSucceeded.first { it }
                    if (completed || !discoveryEnabled() || !needsRefresh()) return@repeatOnLifecycle
                    val idle = awaitIdleWindow(::hasActiveTraffic)
                    Timber.tag(TAG).d("Automatic edge discovery idle window found=%s", idle)
                    while (!completed && discoveryEnabled() && needsRefresh()) {
                        val network = connectivity?.activeNetwork
                        if (network == null) {
                            delay(IDLE_CHECK_MS)
                            continue
                        }
                        val expectedGeneration = generation.get()
                        val result = withContext(Dispatchers.IO) {
                            scanOnNetwork(network, automatic = true)?.also { saveResult(it, expectedGeneration) }
                        }
                        if (result == null) {
                            delay(IDLE_CHECK_MS)
                            continue
                        }
                        completed = true
                    }
                }
            } finally {
                if (!completed) started = false
            }
        }
    }

    fun hasActiveTraffic(): Boolean =
        inFlight.get() != 0 || CronetInterceptor.hasActiveRequests()

    private fun discoveryEnabled(): Boolean =
        Shaft.sSettings?.isDirectConnect == true && CfPreferredEdgeStore.DefaultBackend.loadConfigured().isBlank()

    private fun needsRefresh(): Boolean =
        CfDiscoveredEdges.load().needsRefresh(ImageHostManager.isCloudflareEdgeMode(), System.currentTimeMillis())

    private suspend fun scanOnNetwork(network: Network, automatic: Boolean): ScanResult? = coroutineScope {
        val scan = async { scan(network, automatic) }
        val watcher = launch {
            while (scan.isActive) {
                delay(IDLE_CHECK_MS)
                if (connectivity?.activeNetwork != network || !discoveryEnabled()) scan.cancel()
            }
        }
        try {
            scan.join()
            if (scan.isCancelled || connectivity?.activeNetwork != network || !discoveryEnabled()) null else scan.await()
        } finally {
            watcher.cancelAndJoin()
        }
    }

    private suspend fun scan(network: Network, automatic: Boolean): ScanResult {
        _report.value = "正在通过系统 DNS 查找 Cloudflare IPv4 地址…"
        val alpnMode = CronetAlpnMode.fromId(Shaft.sSettings?.cronetAlpnMode)
        val currentApiIp = CronetInterceptor.getActiveEdgeIp()
        val currentImageIp = CronetInterceptor.getActiveImageEdgeIp().takeIf { ImageHostManager.isCloudflareEdgeMode() }
        val currentIps = setOfNotNull(currentApiIp, currentImageIp)
        appendReport("当前边缘 · API / 网页 $currentApiIp · 图片 ${currentImageIp ?: "未启用"}")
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
        val addresses = sourcesByIp.keys + currentIps
        Timber.tag(TAG).d("System DNS produced %d Cloudflare IPv4 candidates", sourcesByIp.size)
        appendReport("找到 ${addresses.size} 个地址，正在并行探测响应…")
        val traceSlots = Semaphore(if (automatic) AUTO_TRACE_CONCURRENCY else TRACE_CONCURRENCY)
        val traceResults = coroutineScope {
            addresses.map { ip ->
                async {
                    traceSlots.withPermit {
                        val times = List(TRACE_ATTEMPTS) { index ->
                            traceResponseMs(ip, alpnMode, index + 1, sourcesByIp[ip].orEmpty(), ip in currentIps)
                        }.filterNotNull()
                        traceMeasurement(ip, times)
                    }
                }
            }.awaitAll().filterNotNull()
        }
        val ranked = rankTraceCandidates(traceResults)
        currentIps.forEach { ip ->
            val baseline = ranked.firstOrNull { it.ip == ip }
            appendReport(
                if (baseline == null) {
                    "当前 $ip · Trace 无有效响应"
                } else {
                    "当前 $ip · Trace ${baseline.responseMs} ms · 失败 ${baseline.failedAttempts} 次"
                },
            )
        }
        val selected = ranked.take(IMAGE_CANDIDATE_LIMIT)
        Timber.tag(TAG).i("Trace shortlist (%d): %s", selected.size, selected)
        appendReport("响应探测完成，${traceResults.size} 个地址通过，${selected.size} 个入围。")
        selected.forEach { appendReport("${it.ip} · 响应 ${it.responseMs} ms · 失败 ${it.failedAttempts} 次") }
        val apiIp = selectVerifiedApiEdge(ranked, currentApiIp) { candidateIp ->
            verifyApiEdge(candidateIp, alpnMode)
        }?.ip
        if (currentImageIp == null) {
            appendReport("当前图片源只测响应耗时。")
            return ScanResult(currentApiIp, null, apiIp, null, emptyList())
        }
        // Run these sequentially so the samples do not compete for bandwidth.
        suspend fun sample(ip: String): ImageMeasurement? {
            appendReport("正在测试 $ip 的整图收取耗时…")
            val result = withTimeoutOrNull(IMAGE_TIMEOUT_MS) { measureImage(ip, alpnMode) }
            appendReport(if (result == null) "$ip · 未取得图片测速样本" else formatMeasurements(listOf(result)))
            if (result == null) Timber.tag(TAG).d("No image throughput sample for %s", ip)
            return result
        }
        val currentImage = sample(currentImageIp)
        val candidates = collectImageSamples(
            sourcesByIp.keys.filterNot { it == currentImageIp },
            ::sample,
        )
        val imageIp = selectImageEdge(candidates, currentImage)?.ip
        return ScanResult(currentApiIp, currentImageIp, apiIp, imageIp, listOfNotNull(currentImage) + candidates)
    }

    private suspend fun traceResponseMs(
        ip: String,
        mode: CronetAlpnMode,
        number: Int,
        dnsSources: List<String>,
        current: Boolean,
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
            "Trace %s attempt=%d/%d ALPN=%s negotiated=%s http=%s elapsed=%dms dnsSources=%s current=%s result=%s",
            ip,
            number,
            TRACE_ATTEMPTS,
            mode.id,
            attempt.protocol ?: "-",
            code?.toString() ?: "-",
            attempt.elapsedMs,
            dnsSources.joinToString(","),
            current,
            reason,
        )
        attempt.elapsedMs.takeIf { success }
    }

    private suspend fun verifyApiEdge(ip: String, mode: CronetAlpnMode): Boolean = runInterruptible(Dispatchers.IO) {
        val attempt = try {
            CronetEdgeRouter.probeApiEdgeWithCronet(context, ip, API_ADMISSION_TIMEOUT_MS, AtomicBoolean(), mode)
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "API admission %s ALPN=%s: %s", ip, mode.id, e.message ?: e.javaClass.simpleName)
            return@runInterruptible false
        } catch (e: UnsatisfiedLinkError) {
            Timber.tag(TAG).d(e, "API admission %s ALPN=%s: Cronet native library unavailable", ip, mode.id)
            return@runInterruptible false
        }
        if (Thread.currentThread().isInterrupted) return@runInterruptible false
        val admitted = isApiEdgeAdmitted(attempt)
        val summary = when {
            admitted -> "HTTP ${attempt.httpCode} · ${attempt.protocol ?: "-"} · ${attempt.elapsedMs} ms"
            attempt.edgeIpRestricted -> "CF Error 1034（受限边缘 IP）"
            attempt.httpCode != null -> "HTTP ${attempt.httpCode} ${attempt.traceResponseHeaders.orEmpty()}".trim()
            else -> attempt.error ?: "无响应"
        }
        Timber.tag(TAG).i(
            "API admission %s ALPN=%s admitted=%s http=%s origin=%s restricted=%s proto=%s elapsed=%dms",
            ip,
            mode.id,
            admitted,
            attempt.httpCode?.toString() ?: "-",
            attempt.reachedOrigin,
            attempt.edgeIpRestricted,
            attempt.protocol ?: "-",
            attempt.elapsedMs,
        )
        appendReport("API 准入 · $ip · ${if (admitted) "通过" else "拒绝"}（$summary）")
        admitted
    }

    private suspend fun measureImage(ip: String, mode: CronetAlpnMode): ImageMeasurement? {
        val router = CronetEdgeRouter.forImageMeasurement(context, ip, mode)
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
                val body = response.body?.takeIf { response.code == 200 } ?: return@measure null
                val headersAt = System.nanoTime()
                var firstByteAt = 0L
                val input = object : FilterInputStream(body.byteStream()) {
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                        super.read(buffer, offset, length).also { count ->
                            if (count > 0 && firstByteAt == 0L) firstByteAt = System.nanoTime()
                        }
                }
                val (bytes, truncated) = ImageProbeSample.readCapped(input, ImageProbeSample.MAX_BYTES)
                if (truncated || ImageProbeSample.imageMagic(bytes) == null) return@measure null
                val expectedBytes = body.contentLength()
                if (expectedBytes >= 0 && expectedBytes != bytes.size.toLong()) return@measure null
                val finishedAt = System.nanoTime()
                val transferNs = (finishedAt - headersAt).coerceAtLeast(1)
                ImageMeasurement(
                    ip,
                    TimeUnit.NANOSECONDS.toMillis(firstByteAt - start),
                    bytes.size,
                    bytes.size * 1_000_000_000L / transferNs,
                    response.protocol.toString(),
                    TimeUnit.NANOSECONDS.toMillis(finishedAt - start).coerceAtLeast(1),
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

    internal data class ImageMeasurement(
        @SerializedName("ip") val ip: String,
        @SerializedName("imageTtfbMs") val imageTtfbMs: Long,
        @SerializedName("bytes") val bytes: Int,
        @SerializedName("bytesPerSecond") val bytesPerSecond: Long,
        @SerializedName("protocol") val protocol: String,
        @SerializedName("imageTotalMs") val imageTotalMs: Long,
    )

    private data class ScanResult(
        val currentApiIp: String,
        val currentImageIp: String?,
        val apiIp: String?,
        val imageIp: String?,
        val images: List<ImageMeasurement>,
    )

    companion object {
        private const val TAG = "CfEdgeDiscovery"
        private const val STORE_KEY = "cf_edge_discovery_measurements_v1"
        private const val IDLE_CHECK_MS = 200L
        private const val AUTO_IDLE_WAIT_MS = 10_000L
        private const val DNS_TIMEOUT_MS = 700L
        private const val TRACE_TIMEOUT_MS = 1_600L
        private const val API_ADMISSION_TIMEOUT_MS = 2_500L
        private const val IMAGE_TIMEOUT_MS = 8_000L
        private const val TRACE_ATTEMPTS = 2
        private const val TRACE_CONCURRENCY = 8
        private const val AUTO_TRACE_CONCURRENCY = 3
        private const val API_ADMISSION_CANDIDATE_LIMIT = 5
        private const val IMAGE_CANDIDATE_LIMIT = 5
        private val TRACE_URL = "https://speed.cloudflare.com/cdn-cgi/trace".toHttpUrl()
        private val IO_EXECUTOR = Dispatchers.IO.asExecutor()
        internal val SEED_HOSTS = listOf(
            "www.visa.com",
            "dynadot.com",
            "www.shopify.com",
            "www.wemod.com",
            "imgs.hcaptcha.com",
            "www.udemy.com",
            "www.speedtest.net",
            "z.ainsource.com",
        )

        internal suspend fun awaitIdleWindow(isBusy: () -> Boolean): Boolean =
            withTimeoutOrNull(AUTO_IDLE_WAIT_MS) {
                while (isBusy()) delay(IDLE_CHECK_MS)
                true
            } ?: false

        internal fun traceMeasurement(ip: String, successfulTimes: List<Long>): TraceMeasurement? =
            successfulTimes.takeIf { it.isNotEmpty() }?.let {
                TraceMeasurement(ip, it.average().toLong(), TRACE_ATTEMPTS - it.size)
            }

        internal fun rankTraceCandidates(results: List<TraceMeasurement>): List<TraceMeasurement> =
            results.sortedWith(compareBy({ it.failedAttempts }, { it.responseMs }, { it.ip }))

        internal fun isApiEdgeAdmitted(attempt: CronetEdgeRouter.ProbeAttempt): Boolean {
            if (attempt.edgeIpRestricted) return false
            val code = attempt.httpCode ?: return false
            if (code == 403) return false
            return code in 200..299 || (code in 400..499 && attempt.reachedOrigin)
        }

        internal fun selectApiEdge(ranked: List<TraceMeasurement>, currentIp: String): TraceMeasurement? {
            val current = ranked.firstOrNull { it.ip == currentIp }
            if (current == null) return ranked.firstOrNull { CloudflareIpv4Ranges.isCloudflareIpv4(it.ip) }
            return ranked.firstOrNull {
                it.ip != currentIp && CloudflareIpv4Ranges.isCloudflareIpv4(it.ip) &&
                    withinBaseline(it.responseMs, it.failedAttempts, current.responseMs, current.failedAttempts)
            } ?: current
        }

        /**
         * 选出最终 `apiIp` 前逐个对 `app-api.pixiv.net` 做准入校验：
         * 1. 先按 Trace 排名校验满足基线预算的非当前候选，命中首个通过准入的即返回；
         * 2. 若都未通过，校验当前基线 `currentIp`；仍健康则保留当前；
         * 3. 若当前基线本身已失效（例如旧版缓存了 1034 受限 IP），放开延迟预算继续校验其余候选，
         *    避免损坏的基线卡死健康边缘切换。
         */
        internal suspend fun selectVerifiedApiEdge(
            ranked: List<TraceMeasurement>,
            currentIp: String,
            verifyApiEdge: suspend (String) -> Boolean,
        ): TraceMeasurement? {
            val validRanked = ranked.filter { CloudflareIpv4Ranges.isCloudflareIpv4(it.ip) }
            val current = validRanked.firstOrNull { it.ip == currentIp }
            val withinBudget = if (current == null) {
                validRanked
            } else {
                validRanked.filter {
                    it.ip != currentIp &&
                        withinBaseline(it.responseMs, it.failedAttempts, current.responseMs, current.failedAttempts)
                }
            }
            val checked = LinkedHashSet<String>()
            suspend fun check(candidate: TraceMeasurement): Boolean {
                if (checked.size >= API_ADMISSION_CANDIDATE_LIMIT) return false
                if (!checked.add(candidate.ip)) return false
                return verifyApiEdge(candidate.ip)
            }
            val withinBudgetLimit = if (current != null) {
                API_ADMISSION_CANDIDATE_LIMIT - 1
            } else {
                API_ADMISSION_CANDIDATE_LIMIT
            }
            for (candidate in withinBudget) {
                if (checked.size >= withinBudgetLimit) break
                if (check(candidate)) return candidate
            }
            if (current != null && check(current)) {
                return current
            }
            // 当前基线不在榜或自身未通过 app-api 准入：继续放开延迟预算寻找可用健康边缘。
            for (candidate in validRanked) {
                if (candidate.ip in checked) continue
                if (checked.size >= API_ADMISSION_CANDIDATE_LIMIT) break
                if (check(candidate)) return candidate
            }
            return null
        }

        internal fun selectImageEdge(candidates: List<ImageMeasurement>, current: ImageMeasurement?): ImageMeasurement? {
            val measured = listOfNotNull(current) + candidates
            val fastestMs = measured.minOfOrNull { it.imageTotalMs } ?: return null
            val closeEnoughMs = fastestMs + maxOf(20L, fastestMs / 20)
            return measured.filter { it.imageTotalMs <= closeEnoughMs }.minWithOrNull(
                compareBy<ImageMeasurement> { it.imageTtfbMs }
                    .thenByDescending { it.bytesPerSecond }
                    .thenBy { it.imageTotalMs },
            )
        }

        private fun withinBaseline(ms: Long, failures: Int, currentMs: Long, currentFailures: Int): Boolean =
            failures <= currentFailures && ms <= currentMs + maxOf(50L, currentMs / 4)

        internal suspend fun <T : Any> collectImageSamples(
            candidates: List<String>,
            measure: suspend (String) -> T?,
        ): List<T> = buildList {
            for (candidate in candidates) {
                measure(candidate)?.let(::add)
                if (size == IMAGE_CANDIDATE_LIMIT) break
            }
        }
    }
}
