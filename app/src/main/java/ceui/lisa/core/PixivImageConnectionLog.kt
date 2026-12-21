package ceui.lisa.core

import ceui.lisa.BuildConfig
import ceui.pixiv.download.ImageHeaderHedgeCall
import ceui.pixiv.download.ImageRangeRequestTiming
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import okhttp3.Call
import okhttp3.Connection
import okhttp3.ConnectionPool
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import timber.log.Timber

internal data class GlideImageTraceId(val value: String)

internal class PixivImageConnectionLog private constructor(
    private val traceId: GlideImageTraceId?,
    private val pool: ConnectionPool,
) : EventListener() {
    private var startedAtNs = 0L
    private var startedAtEpochMs: Long? = null
    private var connectAttempts = 0
    private var connects = 0
    private val connectionIds = mutableListOf<String>()
    private var protocol: Protocol? = null
    private var httpCode: Int? = null
    private var serverClose = false
    private var contentLength: Long? = null
    private var bodyBytes: Long? = null
    private val phases = traceId?.let { mutableListOf<String>() }
    private val poolSamples = mutableListOf<String>()

    override fun dnsStart(call: Call, domainName: String) {
        mark("dnsStart")
    }

    override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
        mark("dnsEnd")
    }

    override fun secureConnectStart(call: Call) {
        mark("tlsStart")
    }

    override fun secureConnectEnd(call: Call, handshake: Handshake?) {
        mark("tlsEnd")
    }

    override fun requestHeadersStart(call: Call) {
        mark("requestHeadersStart")
    }

    override fun requestHeadersEnd(call: Call, request: Request) {
        ImageRangeRequestTiming.markRequestSent(call)
        mark("requestSent")
    }

    override fun responseBodyStart(call: Call) {
        mark("bodyStart")
    }

    override fun callStart(call: Call) {
        startedAtNs = System.nanoTime()
        if (traceId != null) startedAtEpochMs = System.currentTimeMillis()
        samplePool("start")
    }

    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        connectAttempts++
        mark("connectStart")
        samplePool("dial")
    }

    override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) {
        connects++
        mark("connectEnd")
    }

    override fun connectionAcquired(call: Call, connection: Connection) {
        connectionIds.add(System.identityHashCode(connection).toString(16))
        protocol = connection.protocol()
        samplePool("acquired")
        if (phases != null) {
            mark("connAcquired")
            val socket = connection.socket()
            val peer = connection.route().socketAddress
            val tls = connection.handshake()?.tlsVersion?.javaName
            phases.add(
                "localIp=${socket.localAddress?.hostAddress ?: "-"} localPort=${socket.localPort} " +
                    "peer=${socket.inetAddress?.hostAddress ?: peer.address?.hostAddress ?: "-"} " +
                    "peerPort=${socket.port.takeIf { it > 0 } ?: peer.port} tls=${tls ?: "-"}",
            )
        }
    }

    override fun connectionReleased(call: Call, connection: Connection) {
        mark("connReleased")
        samplePool("released")
    }

    override fun responseHeadersEnd(call: Call, response: Response) {
        mark("headers")
        if (phases != null) {
            val contentEncoding = response.header("Content-Encoding") ?: "identity"
            val transferEncoding = response.header("Transfer-Encoding") ?: "-"
            phases.add(
                "contentEncoding=${contentEncoding.replace(" ", "")} transferEncoding=${transferEncoding.replace(" ", "")}",
            )
        }
        httpCode = response.code
        serverClose = serverClose || response.headers("Connection").any { it.equals("close", ignoreCase = true) }
        contentLength = response.header("Content-Length")?.toLongOrNull()
        bodyBytes = null
    }

    override fun responseBodyEnd(call: Call, byteCount: Long) {
        mark("bodyEnd")
        bodyBytes = byteCount
    }

    override fun callEnd(call: Call) {
        logResult(call, null)
    }

    override fun callFailed(call: Call, ioe: IOException) {
        logResult(call, ioe)
    }

    private fun logResult(call: Call, failure: IOException?) {
        val result = when {
            call.isCanceled() -> "canceled"
            failure != null -> "failed"
            else -> "completed"
        }
        val route = when {
            connectionIds.isEmpty() -> "none"
            connectAttempts == 0 -> "pooled"
            else -> "dialed"
        }
        val endedAtNs = System.nanoTime()
        val elapsedMs = (endedAtNs - startedAtNs) / 1_000_000
        val timeline = phases?.let {
            " trace=${traceId?.value} startAtMs=${startedAtNs / 1_000_000} " +
                "startEpochMs=$startedAtEpochMs ${it.joinToString(" ")} callEndAtMs=${endedAtNs / 1_000_000}"
        }.orEmpty()
        Timber.tag(TAG).d(
            "host=${call.request().url.host} result=$result route=$route conn=${connectionIds.joinToString(",").ifEmpty { "-" }} " +
                "protocol=${protocol ?: "-"} connectAttempts=$connectAttempts connects=$connects " +
                "http=${httpCode ?: "-"} serverClose=$serverClose " +
                "bodyBytes=${bodyBytes ?: "-"} contentLength=${contentLength ?: "-"} " +
                "elapsedMs=$elapsedMs error=${failure?.javaClass?.simpleName ?: "-"}$timeline " +
                "poolSamples=${poolSamples.joinToString(",")}",
        )
    }

    // stage:monotonicMs:total:idle. Both counters cover the whole shared OkHttp pool.
    private fun samplePool(stage: String) {
        val atMs = System.nanoTime() / 1_000_000
        poolSamples.add("$stage:$atMs:${pool.connectionCount()}:${pool.idleConnectionCount()}")
    }

    private fun mark(stage: String) {
        phases?.add("${stage}AtMs=${System.nanoTime() / 1_000_000}")
    }

    companion object {
        private const val HOST = "i.pximg.net"
        private const val TAG = "PixivImageConnection"

        private fun factory(pool: ConnectionPool) = Factory { call ->
            val request = call.request()
            val trace = request.tag(GlideImageTraceId::class.java)
            val range = request.header("Range")
            val requestTrace = when {
                trace != null && range != null -> GlideImageTraceId("${trace.value}/$range")
                trace != null && request.tag(ImageHeaderHedgeCall.Backup::class.java) != null ->
                    GlideImageTraceId("${trace.value}/header-hedge")
                else -> trace
            }
            if (request.url.host == HOST || requestTrace != null) {
                PixivImageConnectionLog(requestTrace, pool)
            } else {
                ImageRangeRequestTiming.LISTENER
            }
        }

        @JvmStatic
        fun forGlide(client: OkHttpClient): OkHttpClient =
            if (BuildConfig.IS_DEBUG_MODE) {
                client.newBuilder().eventListenerFactory(factory(client.connectionPool)).build()
            } else {
                client
            }
    }
}
