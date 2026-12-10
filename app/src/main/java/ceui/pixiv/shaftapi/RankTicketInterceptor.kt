package ceui.pixiv.shaftapi

import ceui.lisa.network.ShaftApiV2Client
import ceui.pixiv.ui.usage.MembershipTier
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
 * （含可能的路径前缀）。路径与筛选参数精确对齐两端服务端，返回该请求所需的最低档位（PRO / MAX / null）：
 * - 免费榜与元数据选择器返回 null，拦截器直接透传，不取票也不经明文 HTTP 传票；
 * - PRO 用户访问 MAX 榜时，[RankTicketSource] 看到所需档位为 MAX 即返回 null，不白发 PRO 票据。
 */
object RankTicketRoutes {
    const val HEADER = "X-Shaft-Entitlement"
    const val PREVIEW_HEADER = "X-Shaft-Rank-Preview"
    const val PLAN_REQUIRED = "plan_required"

    private const val PIXSHAFT_HOST = "pixshaft.com"

    private val PIXSHAFT_MAX_PATHS = setOf(
        "/v1/discover/tag-rank",
        "/v1/corpus/tags",
    )

    /** 相对 v2 BASE_URL 路径前缀，整条路由都属于 PRO 付费榜单（无需看 query）。 */
    private val V2_PRO_PATHS = setOf(
        "api/v1/discover/series",
        "api/v1/discover/wallpapers",
        "api/v1/trending/users",
    )

    /** `/discover/most-bookmarked` 的 PRO 筛选参数（`year` 单独归 MAX，对齐 v2 `mostBookmarkedRequiredTier`）。 */
    private val MOST_BOOKMARKED_PRO_PARAMS = listOf("month", "tag", "length")

    private val v2Base: HttpUrl? by lazy { ShaftApiV2Client.BASE_URL.toHttpUrlOrNull() }

    fun requiredTier(url: HttpUrl): MembershipTier? = requiredTier(url, v2Base)

    fun isProtected(url: HttpUrl): Boolean = requiredTier(url) != null

    internal fun isProtected(url: HttpUrl, v2Base: HttpUrl?): Boolean = requiredTier(url, v2Base) != null

    internal fun requiredTier(url: HttpUrl, v2Base: HttpUrl?): MembershipTier? {
        if (url.isHttps && url.host == PIXSHAFT_HOST && url.port == 443) {
            return if (url.encodedPath in PIXSHAFT_MAX_PATHS) MembershipTier.MAX else null
        }
        if (v2Base == null) return null
        if (url.scheme != v2Base.scheme || url.host != v2Base.host || url.port != v2Base.port) return null
        val prefix = v2Base.encodedPath
        val path = url.encodedPath
        if (!path.startsWith(prefix)) return null
        return when (path.substring(prefix.length)) {
            in V2_PRO_PATHS -> MembershipTier.PRO
            // `/discover/artists`: 仅 sort=avg 是 MAX 画师均分榜；sort=total 为免费画师总榜。
            "api/v1/discover/artists" ->
                if (url.queryParameter("sort") == "avg") MembershipTier.MAX else null
            "api/v1/discover/most-bookmarked" -> when {
                !url.queryParameter("year").isNullOrBlank() -> MembershipTier.MAX
                MOST_BOOKMARKED_PRO_PARAMS.any { !url.queryParameter(it).isNullOrBlank() } -> MembershipTier.PRO
                else -> null
            }
            else -> null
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
 * 挂在 [ShaftApiV2Client] 与 pixshaft 第一方 client 上（媒体 client 不挂）。在以下两种票据被拒场景下
 * （票刚过期 / 服务端密钥轮换 / 档位刚变），向 [RankTicketSource] 强制换一张新票并**只重试一次**：
 * 1. 翻页收到 403 `plan_required`；
 * 2. 客户端本地满足该榜档位且附带了票据，但首屏（含不分页的 `/v1/corpus/tags`）仍被服务端降级回
 *    `200` + `X-Shaft-Rank-Preview: 1`。
 *
 * 本地不满足档位（免费用户 / PRO 看 MAX 榜）时 source 返回 null，既不附头也不重试。
 * 签发接口本身不在受保护路由表里，取票请求不会再进本拦截器，无递归。取票异常一律降级为不附头：
 * 鉴权失败最多拿到预览页，不能让一张票把整个请求炸掉。
 */
class RankTicketInterceptor internal constructor(
    private val requiredTier: (HttpUrl) -> MembershipTier?,
    /** 懒解析：OkHttpClient 可能先于 Application 注入完成被构造。 */
    private val ticketSource: () -> RankTicketSource,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val required = requiredTier(request.url) ?: return chain.proceed(request)
        val source = runCatching(ticketSource)
            .onFailure { Timber.w(it, "rank ticket source unavailable") }
            .getOrNull() ?: return chain.proceed(request.withoutTicket())

        val ticket = runCatching { source.currentTicket(required) }.getOrNull()
        val response = chain.proceed(request.withTicket(ticket))
        val rejected = (response.code == FORBIDDEN && isPlanRequired(response)) ||
            (ticket != null && response.isSuccessful && response.header(RankTicketRoutes.PREVIEW_HEADER) == "1")
        if (!rejected) return response

        val renewed = runCatching { source.renewAfterRejection(required, ticket) }.getOrNull()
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
            requiredTier = RankTicketRoutes::requiredTier,
            ticketSource = ticketSource,
        )
    }
}
