package ceui.pixiv.shaftapi

import ceui.lisa.network.ShaftApiV2Client
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import timber.log.Timber

/**
 * 付费榜单服务端鉴权的路由表与错误识别（契约见服务端 `src/rank-ticket.js`）。
 *
 * 只认同源：pixshaft.com 走 HTTPS:443，shaft-api-v2 走 [ShaftApiV2Client.BASE_URL] 的 scheme/host/port
 * （含可能的路径前缀）。路径精确匹配，`next_url` 翻页（`…ByUrl`）是同一路径带不同 query，同样命中。
 */
object RankTicketRoutes {
    const val HEADER = "X-Shaft-Entitlement"
    const val PLAN_REQUIRED = "plan_required"

    private const val PIXSHAFT_HOST = "pixshaft.com"

    private val PIXSHAFT_PATHS = setOf(
        "/v1/discover/tag-rank",
        "/v1/corpus/tags",
    )

    /** 相对 v2 BASE_URL 路径前缀，整条路由都属于付费榜单（无需看 query）。 */
    private val V2_ALWAYS_PAID_PATHS = setOf(
        "api/v1/discover/series",
        "api/v1/discover/wallpapers",
        "api/v1/trending/users",
    )

    /** `/discover/most-bookmarked` 与免费榜共用路径，仅带这些筛选参数时才是付费榜（对齐 v2 `mostBookmarkedRequiredTier`）。 */
    private val MOST_BOOKMARKED_PAID_PARAMS = listOf("year", "month", "tag", "length")

    private val v2Base: HttpUrl? by lazy { ShaftApiV2Client.BASE_URL.toHttpUrlOrNull() }

    fun isProtected(url: HttpUrl): Boolean = isProtected(url, v2Base)

    internal fun isProtected(url: HttpUrl, v2Base: HttpUrl?): Boolean {
        if (url.isHttps && url.host == PIXSHAFT_HOST && url.port == 443) {
            return url.encodedPath in PIXSHAFT_PATHS
        }
        if (v2Base == null) return false
        if (url.scheme != v2Base.scheme || url.host != v2Base.host || url.port != v2Base.port) return false
        val prefix = v2Base.encodedPath
        val path = url.encodedPath
        if (!path.startsWith(prefix)) return false
        return when (path.substring(prefix.length)) {
            in V2_ALWAYS_PAID_PATHS -> true
            // `/discover/artists`: 仅 sort=avg 是 MAX 画师均分榜；sort=total 为免费画师总榜。
            "api/v1/discover/artists" -> url.queryParameter("sort") == "avg"
            "api/v1/discover/most-bookmarked" -> MOST_BOOKMARKED_PAID_PARAMS.any {
                !url.queryParameter(it).isNullOrBlank()
            }
            else -> false
        }
    }

    /**
     * 识别 403 `plan_required` 错误体：pixshaft-api 是扁平 `{error:"plan_required", requiredTier}`，
     * shaft-api-v2 是 `{error:{code:"plan_required", user_message}, requiredTier}`。非 JSON / 其它错误一律 false。
     */
    fun isPlanRequired(body: String?): Boolean = parsePlanRequired(body) != null

    /** 返回 `requiredTier`（可能为空串）；不是 plan_required 时为 null。 */
    fun parsePlanRequired(body: String?): String? {
        if (body.isNullOrBlank()) return null
        val json = runCatching { JsonParser.parseString(body) }.getOrNull()
            ?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val error = json.get("error") ?: return null
        val code = when {
            error.isJsonObject -> error.asJsonObject.get("code").stringOrNull()
            else -> error.stringOrNull()
        }
        if (code != PLAN_REQUIRED) return null
        return json.get("requiredTier").stringOrNull().orEmpty()
    }

    private fun JsonElement?.stringOrNull(): String? =
        this?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
}

/**
 * 给受保护的付费榜单请求附 `X-Shaft-Entitlement` 票据。
 *
 * 挂在 [ShaftApiV2Client] 与 pixshaft 第一方 client 上（媒体 client 不挂）。收到 403 `plan_required`
 * 时（票过期 / 换了签名密钥 / 刚切档位），向 [RankTicketSource] 强制换一张新票并**只重试一次**；
 * 本地本就是免费档时 source 返回 null，不重试，让 403 原样交给页面。
 *
 * 签发接口本身不在受保护路由表里，取票请求不会再进本拦截器，无递归。取票异常一律降级为不附头：
 * 鉴权失败最多拿到预览页，不能让一张票把整个请求炸掉。
 */
class RankTicketInterceptor internal constructor(
    private val isProtected: (HttpUrl) -> Boolean,
    /** 懒解析：OkHttpClient 可能先于 Application 注入完成被构造。 */
    private val ticketSource: () -> RankTicketSource,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!isProtected(request.url)) return chain.proceed(request)
        val source = runCatching(ticketSource)
            .onFailure { Timber.w(it, "rank ticket source unavailable") }
            .getOrNull() ?: return chain.proceed(request.withoutTicket())

        val ticket = runCatching { source.currentTicket() }.getOrNull()
        val response = chain.proceed(request.withTicket(ticket))
        if (response.code != FORBIDDEN || !isPlanRequired(response)) return response

        val renewed = runCatching { source.renewAfterRejection(ticket) }.getOrNull()
        if (renewed == null || renewed == ticket) return response
        response.close()
        return chain.proceed(request.withTicket(renewed))
    }

    private fun isPlanRequired(response: Response): Boolean =
        runCatching { RankTicketRoutes.isPlanRequired(response.peekBody(PEEK_BYTES).string()) }
            .getOrDefault(false)

    private fun Request.withTicket(ticket: String?): Request =
        if (ticket.isNullOrEmpty()) withoutTicket() else newBuilder().header(RankTicketRoutes.HEADER, ticket).build()

    /** 调用方手写的同名头一律剥掉：票据只能由本拦截器决定。 */
    private fun Request.withoutTicket(): Request =
        if (header(RankTicketRoutes.HEADER) == null) this else newBuilder().removeHeader(RankTicketRoutes.HEADER).build()

    companion object {
        private const val FORBIDDEN = 403
        private const val PEEK_BYTES = 4096L

        /** 生产装配：同源付费榜单路由表 + 调用方提供的 [RankTicketSource] 懒加载缝。 */
        fun create(ticketSource: () -> RankTicketSource): RankTicketInterceptor = RankTicketInterceptor(
            isProtected = RankTicketRoutes::isProtected,
            ticketSource = ticketSource,
        )
    }
}
