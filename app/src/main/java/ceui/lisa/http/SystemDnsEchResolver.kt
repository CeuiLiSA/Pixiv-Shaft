package ceui.lisa.http

import android.content.Context
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.Network
import android.os.Build
import android.os.CancellationSignal
import androidx.annotation.RequiresApi
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import timber.log.Timber

/**
 * 二级回退路径：通过系统 DNS 查询 `HTTPS`（TYPE 65）记录获取共享的 Cloudflare `ECHConfigList`。
 *
 * - API 29+ 优先使用 `android.net.DnsResolver.rawQuery(..., TYPE_HTTPS=65)`；
 * - API 24–28 或 `DnsResolver` 失败时，读取当前活动网络 `LinkProperties.dnsServers` 并构造原始
 *   UDP DNS `HTTPS(65)` 报文发送至系统 DNS 端口 53。
 */
internal object SystemDnsEchResolver {

    enum class QueryMethod {
        DNS_RESOLVER_API29,
        RAW_UDP_DNS,
        NONE,
    }

    data class AttemptDetail(
        val method: QueryMethod,
        val target: String,
        val success: Boolean,
        val elapsedMs: Long,
        val detail: String,
    )

    data class ProbeResult(
        val host: String,
        val echConfigList: ByteArray?,
        val method: QueryMethod,
        val dnsServer: String?,
        val dnsServersDiscovered: List<String>,
        val elapsedMs: Long,
        val attempts: List<AttemptDetail>,
        val error: String?,
    ) {
        val isSuccess: Boolean
            get() = echConfigList != null && DnsWireCodec.isValidEchConfigList(echConfigList)
    }

    private const val TAG = "SystemDnsEchResolver"
    internal const val CLOUDFLARE_ECH_HOST = "cloudflare-ech.com"
    private const val DNS_PORT = 53
    private const val MAX_UDP_DNS_PACKET = 4096

    private val random = SecureRandom()
    private val resolverExecutor: ExecutorService by lazy {
        val seq = AtomicInteger(1)
        Executors.newCachedThreadPool { r ->
            Thread(r, "sys-dns-ech-${seq.getAndIncrement()}").apply { isDaemon = true }
        }
    }

    fun queryEchConfigListBlocking(
        context: Context,
        host: String = CLOUDFLARE_ECH_HOST,
        timeoutMs: Long = 2500L,
        cancelCheck: () -> Boolean = { false },
    ): ByteArray? = probeEchConfigListBlocking(context, host, timeoutMs, cancelCheck).echConfigList

    fun probeEchConfigListBlocking(
        context: Context,
        host: String = CLOUDFLARE_ECH_HOST,
        timeoutMs: Long = 2500L,
        cancelCheck: () -> Boolean = { false },
    ): ProbeResult {
        val startNs = System.nanoTime()
        val elapsedNow = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs).coerceAtLeast(0L) }
        val attempts = ArrayList<AttemptDetail>()
        if (cancelCheck()) {
            return ProbeResult(
                host = host,
                echConfigList = null,
                method = QueryMethod.NONE,
                dnsServer = null,
                dnsServersDiscovered = emptyList(),
                elapsedMs = elapsedNow(),
                attempts = attempts,
                error = "cancelled",
            )
        }
        val appContext = context.applicationContext ?: context
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val activeNetwork = cm?.activeNetwork
        val servers = collectSystemDnsServers(cm, activeNetwork)
        val serverNames = servers.map { it.hostAddress ?: it.toString() }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val apiStartNs = System.nanoTime()
            val apiOutcome = runCatching {
                Api29Impl.queryRawHttps(activeNetwork, host, timeoutMs, cancelCheck)
            }.onFailure { err ->
                Timber.tag(TAG).d("DnsResolver rawQuery failed for %s: %s", host, err.message)
            }.getOrElse { err ->
                Api29Outcome(null, null, err.message ?: err.javaClass.simpleName)
            }
            val apiMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - apiStartNs).coerceAtLeast(0L)
            val viaApi = apiOutcome.echBytes
            if (viaApi != null && DnsWireCodec.isValidEchConfigList(viaApi)) {
                attempts.add(
                    AttemptDetail(
                        method = QueryMethod.DNS_RESOLVER_API29,
                        target = "DnsResolver(TYPE_HTTPS=65)",
                        success = true,
                        elapsedMs = apiMs,
                        detail = "rcode=${apiOutcome.rcode ?: 0}, ${viaApi.size} B",
                    ),
                )
                return ProbeResult(
                    host = host,
                    echConfigList = viaApi,
                    method = QueryMethod.DNS_RESOLVER_API29,
                    dnsServer = "Android DnsResolver",
                    dnsServersDiscovered = serverNames,
                    elapsedMs = elapsedNow(),
                    attempts = attempts,
                    error = null,
                )
            } else {
                val reason = apiOutcome.error
                    ?: if (apiOutcome.rcode != null) "rcode=${apiOutcome.rcode}, no ECH SvcParam" else "no answer"
                attempts.add(
                    AttemptDetail(
                        method = QueryMethod.DNS_RESOLVER_API29,
                        target = "DnsResolver(TYPE_HTTPS=65)",
                        success = false,
                        elapsedMs = apiMs,
                        detail = reason,
                    ),
                )
            }
        }

        if (cancelCheck()) {
            return ProbeResult(
                host = host,
                echConfigList = null,
                method = QueryMethod.NONE,
                dnsServer = null,
                dnsServersDiscovered = serverNames,
                elapsedMs = elapsedNow(),
                attempts = attempts,
                error = "cancelled",
            )
        }
        if (servers.isEmpty()) {
            Timber.tag(TAG).w("No system DNS servers available for raw UDP HTTPS query")
            return ProbeResult(
                host = host,
                echConfigList = null,
                method = QueryMethod.NONE,
                dnsServer = null,
                dnsServersDiscovered = emptyList(),
                elapsedMs = elapsedNow(),
                attempts = attempts,
                error = "no system DNS servers",
            )
        }

        val perServerTimeoutMs = (timeoutMs / servers.size.coerceAtMost(2)).coerceIn(800L, 2000L)
        var lastError: String? = attempts.lastOrNull()?.detail
        for (server in servers) {
            if (cancelCheck()) {
                return ProbeResult(
                    host = host,
                    echConfigList = null,
                    method = QueryMethod.NONE,
                    dnsServer = null,
                    dnsServersDiscovered = serverNames,
                    elapsedMs = elapsedNow(),
                    attempts = attempts,
                    error = "cancelled",
                )
            }
            val serverAddr = server.hostAddress ?: server.toString()
            val udpStartNs = System.nanoTime()
            val rawOutcome = runCatching {
                queryViaRawUdp(activeNetwork, server, host, perServerTimeoutMs.toInt())
            }.onFailure { err ->
                Timber.tag(TAG).d(
                    "Raw UDP HTTPS query to %s failed: %s",
                    serverAddr,
                    err.message,
                )
            }.getOrElse { err ->
                UdpOutcome(null, null, err.message ?: err.javaClass.simpleName)
            }
            val udpMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - udpStartNs).coerceAtLeast(0L)
            val rawUdpResult = rawOutcome.echBytes
            if (rawUdpResult != null && DnsWireCodec.isValidEchConfigList(rawUdpResult)) {
                attempts.add(
                    AttemptDetail(
                        method = QueryMethod.RAW_UDP_DNS,
                        target = "$serverAddr:$DNS_PORT",
                        success = true,
                        elapsedMs = udpMs,
                        detail = "rcode=${rawOutcome.rcode ?: 0}, ${rawUdpResult.size} B",
                    ),
                )
                return ProbeResult(
                    host = host,
                    echConfigList = rawUdpResult,
                    method = QueryMethod.RAW_UDP_DNS,
                    dnsServer = "$serverAddr:$DNS_PORT",
                    dnsServersDiscovered = serverNames,
                    elapsedMs = elapsedNow(),
                    attempts = attempts,
                    error = null,
                )
            } else {
                val reason = rawOutcome.error
                    ?: if (rawOutcome.rcode != null) "rcode=${rawOutcome.rcode}, no ECH SvcParam" else "no ECH SvcParam"
                lastError = reason
                attempts.add(
                    AttemptDetail(
                        method = QueryMethod.RAW_UDP_DNS,
                        target = "$serverAddr:$DNS_PORT",
                        success = false,
                        elapsedMs = udpMs,
                        detail = reason,
                    ),
                )
            }
        }
        return ProbeResult(
            host = host,
            echConfigList = null,
            method = QueryMethod.NONE,
            dnsServer = null,
            dnsServersDiscovered = serverNames,
            elapsedMs = elapsedNow(),
            attempts = attempts,
            error = lastError ?: "no valid ECHConfigList returned",
        )
    }

    private data class UdpOutcome(
        val echBytes: ByteArray?,
        val rcode: Int?,
        val error: String?,
    )

    private data class Api29Outcome(
        val echBytes: ByteArray?,
        val rcode: Int?,
        val error: String?,
    )

    private fun collectSystemDnsServers(
        cm: ConnectivityManager?,
        activeNetwork: Network?,
    ): List<InetAddress> {
        if (cm == null) return emptyList()
        val ordered = LinkedHashSet<InetAddress>()
        if (activeNetwork != null) {
            runCatching { cm.getLinkProperties(activeNetwork)?.dnsServers }.getOrNull()?.let {
                ordered.addAll(it)
            }
        }
        if (ordered.isEmpty()) {
            @Suppress("DEPRECATION")
            val allNetworks = runCatching { cm.allNetworks }.getOrNull().orEmpty()
            for (net in allNetworks) {
                runCatching { cm.getLinkProperties(net)?.dnsServers }.getOrNull()?.let {
                    ordered.addAll(it)
                }
            }
        }
        return ordered.sortedBy { if (it is Inet4Address) 0 else 1 }
    }

    private fun queryViaRawUdp(
        network: Network?,
        dnsServer: InetAddress,
        host: String,
        timeoutMs: Int,
    ): UdpOutcome {
        val txId = random.nextInt(0x10000)
        val wireQuery = DnsWireCodec.encodeHttpsQuery(host, txId)
        DatagramSocket().use { socket ->
            socket.soTimeout = timeoutMs
            if (network != null) {
                runCatching { network.bindSocket(socket) }
            }
            val requestPacket = DatagramPacket(wireQuery, wireQuery.size, dnsServer, DNS_PORT)
            socket.send(requestPacket)

            val responseBuf = ByteArray(MAX_UDP_DNS_PACKET)
            val responsePacket = DatagramPacket(responseBuf, responseBuf.size)
            socket.receive(responsePacket)
            val payload = responseBuf.copyOf(responsePacket.length)
            val rcode = if (payload.size >= 4) payload[3].toInt() and 0x0F else null
            val ech = DnsWireCodec.decodeHttpsEchConfigs(payload, expectedTxId = txId).firstOrNull()
            return UdpOutcome(ech, rcode, null)
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private object Api29Impl {
        fun queryRawHttps(
            network: Network?,
            host: String,
            timeoutMs: Long,
            cancelCheck: () -> Boolean,
        ): Api29Outcome {
            val latch = CountDownLatch(1)
            val resultRef = AtomicReference<ByteArray?>(null)
            val rcodeRef = AtomicInteger(-1)
            val errorRef = AtomicReference<String?>(null)
            val signal = CancellationSignal()
            val wireQuery = DnsWireCodec.encodeHttpsQuery(host)
            DnsResolver.getInstance().rawQuery(
                network,
                wireQuery,
                DnsResolver.FLAG_EMPTY,
                resolverExecutor,
                signal,
                object : DnsResolver.Callback<ByteArray> {
                    override fun onAnswer(answer: ByteArray, rcode: Int) {
                        rcodeRef.compareAndSet(-1, rcode)
                        if (rcode == 0) {
                            val ech = DnsWireCodec.decodeHttpsEchConfigs(answer).firstOrNull()
                            resultRef.compareAndSet(null, ech)
                        }
                        latch.countDown()
                    }

                    override fun onError(error: DnsResolver.DnsException) {
                        errorRef.compareAndSet(null, error.message ?: "DnsException(code=${error.code})")
                        latch.countDown()
                    }
                },
            )
            val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (latch.count > 0L) {
                if (cancelCheck()) {
                    signal.cancel()
                    val rc = rcodeRef.get().takeIf { it >= 0 }
                    return Api29Outcome(null, rc, "cancelled")
                }
                val remMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
                if (remMs <= 0L) {
                    signal.cancel()
                    errorRef.compareAndSet(null, "timeout")
                    break
                }
                try {
                    latch.await(minOf(100L, remMs), TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    signal.cancel()
                    Thread.currentThread().interrupt()
                    val rc = rcodeRef.get().takeIf { it >= 0 }
                    return Api29Outcome(null, rc, "interrupted")
                }
            }
            val rc = rcodeRef.get().takeIf { it >= 0 }
            return Api29Outcome(resultRef.get(), rc, errorRef.get())
        }
    }
}
