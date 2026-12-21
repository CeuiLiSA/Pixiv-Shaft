package ceui.lisa.http

import ceui.lisa.utils.Common
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * 多 DoH 端点查询调度：
 * - 并发开启时同时查询所有已启用端点，按完成顺序取第一个有效响应；
 * - 关闭时按列表顺序串行查询，保留原有回退顺序；
 * - cloudflare-dns.com 端点必须实际连接到 Cloudflare 公布的 IPv4 段，否则拒绝该响应并继续等待其它端点；
 * - 全部端点均无有效响应且存在超时或 cloudflare-dns.com 拒绝时，返回全域降级信号。
 */
object DohEndpointQueryEngine {

    class Outcome internal constructor(
        @JvmField val result: DohQueryResult?,
        @JvmField val endpointUrl: String?,
        @JvmField val interrupted: Boolean,
        private val downgrade: Boolean,
    ) {
        fun shouldDowngrade(): Boolean = downgrade
    }

    private class EndpointAttempt(
        val endpoint: String,
        val result: DohQueryResult? = null,
        val error: Throwable? = null,
    )

    @JvmStatic
    fun query(hostname: String, endpoints: List<DohEndpointItem>, concurrent: Boolean): Outcome {
        val endpointsByUrl = LinkedHashMap<String, DohEndpointItem>()
        for (endpoint in endpoints) {
            val trimmed = endpoint.url.trim()
            if (trimmed.isNotEmpty() && !endpointsByUrl.containsKey(trimmed)) {
                endpointsByUrl[trimmed] = endpoint
            }
        }
        return queryWith(
            hostname = hostname,
            endpoints = endpointsByUrl.keys.toList(),
            concurrent = concurrent,
            queryEndpoint = { url ->
                val endpoint = endpointsByUrl.getValue(url)
                DohService.queryARecordsWithProtocolBlocking(
                    endpointUrl = url,
                    hostname = hostname,
                    alpnOrder = DohEndpointConfig.getAlpnOrder(endpoint),
                    h3TimeoutMs = DohEndpointConfig.normalizeH3TimeoutMs(endpoint.h3TimeoutMs),
                )
            },
        )
    }

    internal fun queryWith(
        hostname: String,
        endpoints: List<String>,
        concurrent: Boolean,
        queryEndpoint: (String) -> DohQueryResult,
        executor: ExecutorService? = null,
    ): Outcome {
        val activeEndpoints = endpoints.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (activeEndpoints.isEmpty()) {
            return Outcome(null, null, interrupted = false, downgrade = false)
        }
        return if (concurrent) {
            queryConcurrent(hostname, activeEndpoints, queryEndpoint, executor)
        } else {
            querySerial(hostname, activeEndpoints, queryEndpoint)
        }
    }

    private fun querySerial(
        hostname: String,
        endpoints: List<String>,
        queryEndpoint: (String) -> DohQueryResult,
    ): Outcome {
        var allTimedOut = true
        var anyRejected = false
        for (endpoint in endpoints) {
            if (Thread.currentThread().isInterrupted) {
                return Outcome(null, endpoint, interrupted = true, downgrade = false)
            }
            try {
                val result = queryEndpoint(endpoint)
                if (isAccepted(endpoint, result)) {
                    return Outcome(result, endpoint, interrupted = false, downgrade = false)
                }
                if (isRejectedCloudflareConnection(endpoint, result)) {
                    anyRejected = true
                    logRejected(endpoint, result.connectedIpv4)
                } else {
                    allTimedOut = false
                }
            } catch (t: Throwable) {
                if (t is Error && t !is LinkageError) throw t
                if (Thread.currentThread().isInterrupted) {
                    return Outcome(null, endpoint, interrupted = true, downgrade = false)
                }
                if (DohCloudflareConnection.isCloudflareDohIpRejection(t)) {
                    anyRejected = true
                    logRejected(endpoint, null)
                } else {
                    if (t !is DohAllTimedOutException) {
                        allTimedOut = false
                    }
                    Common.showLog("HttpDns DoH blocking failed for $hostname via $endpoint: ${t.message}")
                }
            }
        }
        return Outcome(null, null, interrupted = false, downgrade = anyRejected || allTimedOut)
    }

    private fun queryConcurrent(
        hostname: String,
        endpoints: List<String>,
        queryEndpoint: (String) -> DohQueryResult,
        executor: ExecutorService?,
    ): Outcome {
        val ownsExecutor = executor == null
        val workExecutor = executor ?: Executors.newFixedThreadPool(endpoints.size) { runnable ->
            Thread(runnable, "doh-endpoint-query").apply { isDaemon = true }
        }
        val completion = ExecutorCompletionService<EndpointAttempt>(workExecutor)
        val endpointByFuture = HashMap<Future<EndpointAttempt>, String>()
        val futures = ArrayList<Future<EndpointAttempt>>(endpoints.size)
        try {
            for (endpoint in endpoints) {
                val future = completion.submit(
                    Callable<EndpointAttempt> {
                        try {
                            EndpointAttempt(endpoint, result = queryEndpoint(endpoint))
                        } catch (t: Throwable) {
                            if (t is Error && t !is LinkageError) throw t
                            EndpointAttempt(endpoint, error = t)
                        }
                    }
                )
                futures.add(future)
                endpointByFuture[future] = endpoint
            }

            var remaining = endpoints.size
            var allTimedOut = true
            var anyRejected = false
            while (remaining > 0) {
                val future = try {
                    completion.take()
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return Outcome(null, null, interrupted = true, downgrade = false)
                }
                remaining--
                val attempt = try {
                    future.get()
                } catch (e: ExecutionException) {
                    val cause = e.cause ?: e
                    if (cause is Error && cause !is LinkageError) throw cause
                    EndpointAttempt(endpointByFuture[future] ?: "", error = cause)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return Outcome(null, null, interrupted = true, downgrade = false)
                }

                val result = attempt.result
                if (result != null) {
                    if (isAccepted(attempt.endpoint, result)) {
                        return Outcome(result, attempt.endpoint, interrupted = false, downgrade = false)
                    }
                    if (isRejectedCloudflareConnection(attempt.endpoint, result)) {
                        anyRejected = true
                        logRejected(attempt.endpoint, result.connectedIpv4)
                    } else {
                        allTimedOut = false
                    }
                } else {
                    val error = attempt.error
                    if (DohCloudflareConnection.isCloudflareDohIpRejection(error)) {
                        anyRejected = true
                        logRejected(attempt.endpoint, null)
                    } else {
                        if (error !is DohAllTimedOutException) {
                            allTimedOut = false
                        }
                        Common.showLog(
                            "HttpDns DoH blocking failed for $hostname via ${attempt.endpoint}: ${error?.message}"
                        )
                    }
                }
            }
            return Outcome(null, null, interrupted = false, downgrade = anyRejected || allTimedOut)
        } finally {
            for (future in futures) {
                if (!future.isDone) {
                    future.cancel(true)
                }
            }
            if (ownsExecutor) {
                workExecutor.shutdownNow()
            }
        }
    }

    internal fun isAccepted(endpointUrl: String, result: DohQueryResult?): Boolean {
        if (result == null || result.ips.isEmpty()) return false
        if (!DohCloudflareConnection.isCloudflareDohEndpoint(endpointUrl)) return true
        return CloudflareIpv4Ranges.isCloudflareIpv4(result.connectedIpv4)
    }

    private fun isRejectedCloudflareConnection(endpointUrl: String, result: DohQueryResult): Boolean =
        result.ips.isNotEmpty() &&
            DohCloudflareConnection.isCloudflareDohEndpoint(endpointUrl) &&
            !CloudflareIpv4Ranges.isCloudflareIpv4(result.connectedIpv4)

    private fun logRejected(endpoint: String, connectedIpv4: String?) {
        Common.showLog(
            "HttpDns DoH ignored $endpoint: connected IP ${connectedIpv4 ?: "unresolved"} is not a Cloudflare IPv4"
        )
    }
}
