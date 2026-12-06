package ceui.lisa.http

import android.os.SystemClock
import com.google.gson.JsonParseException
import com.google.gson.stream.MalformedJsonException
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.ResponseBody
import retrofit2.Call
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.GET
import retrofit2.http.Headers
import retrofit2.http.Query
import retrofit2.http.Url
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

sealed class DohProbeResult {
    data class Success(val latencyMs: Long, val ips: List<String>) : DohProbeResult()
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

        //DOH:DNS over HTTPS
        val CLOUDFLARE_DOH_POINT: String = "https://1.0.0.1/dns-query"
        val DNSSB_DOH_POINT: String = "https://185.222.222.222/dns-query"
        val ALIDNS_DOH_POINT: String = "https://223.5.5.5/dns-query"

        private val serviceCache = ConcurrentHashMap<String, DohService>()

        private val dohClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .protocols(Collections.singletonList(Protocol.HTTP_1_1))
                .followSslRedirects(false)
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(3, TimeUnit.SECONDS)
                .callTimeout(3500, TimeUnit.MILLISECONDS)
                .build()
        }

        private val dynamicService: DohService by lazy {
            Retrofit.Builder()
                .baseUrl("https://1.0.0.1/")
                .addConverterFactory(GsonConverterFactory.create())
                .client(dohClient)
                .build()
                .create(DohService::class.java)
        }

        operator fun invoke(point: String): DohService {
            return serviceCache.getOrPut(point) {
                Retrofit.Builder()
                    .baseUrl(point)
                    .addConverterFactory(GsonConverterFactory.create())
                    .client(dohClient)
                    .build()
                    .create(DohService::class.java)
            }
        }

        @JvmStatic
        @JvmOverloads
        fun queryEndpoint(
            endpointUrl: String,
            name: String?,
            type: String = "A",
        ): Call<CloudFlareDNSResponse> {
            return dynamicService.queryUrl(endpointUrl.trim(), name, type)
        }

        @JvmStatic
        fun queryEndpointWire(
            endpointUrl: String,
            hostname: String,
        ): Call<ResponseBody> {
            val dnsParam = DnsWireCodec.encodeAQueryBase64Url(hostname)
            return dynamicService.queryDnsMessage(endpointUrl.trim(), dnsParam)
        }

        private val PROTOCOL_FALLBACK_HTTP_CODES = setOf(400, 404, 405, 406, 415, 422, 501)
        private const val ENDPOINT_BUDGET_MS = 3500L

        /**
         * 优先尝试 `application/dns-json`，仅在服务端已连通但格式/协议不兼容时回退到
         * RFC 8484 `application/dns-message`（GET ?dns=）；网络/连接超时不重复拨号。
         */
        @JvmStatic
        fun queryARecordsBlocking(endpointUrl: String, hostname: String): List<String> {
            val deadline = SystemClock.elapsedRealtime() + ENDPOINT_BUDGET_MS
            var shouldFallbackToWire = false
            var jsonError: Throwable? = null

            try {
                val response = queryEndpoint(endpointUrl, hostname, "A").execute()
                if (response.isSuccessful) {
                    val ips = extractIpv4s(response.body())
                    if (ips.isNotEmpty()) return ips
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
                return emptyList()
            }

            val wireCall = queryEndpointWire(endpointUrl, hostname)
            wireCall.timeout().timeout(remainingMs, TimeUnit.MILLISECONDS)
            val wireResponse = wireCall.execute()
            if (!wireResponse.isSuccessful) {
                throw IllegalStateException("HTTP ${wireResponse.code()}")
            }
            val bytes = wireResponse.body()?.use { it.bytes() } ?: ByteArray(0)
            return DnsWireCodec.decodeARecords(bytes)
        }

        @JvmStatic
        @JvmOverloads
        fun probeEndpointBlocking(
            endpointUrl: String,
            hostname: String = "app-api.pixiv.net",
        ): DohProbeResult {
            val started = SystemClock.elapsedRealtime()
            return try {
                val ips = queryARecordsBlocking(endpointUrl, hostname)
                val elapsed = (SystemClock.elapsedRealtime() - started).coerceAtLeast(1L)
                if (ips.isEmpty()) {
                    DohProbeResult.Failure(elapsed, "Empty A record")
                } else {
                    DohProbeResult.Success(elapsed, ips)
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
