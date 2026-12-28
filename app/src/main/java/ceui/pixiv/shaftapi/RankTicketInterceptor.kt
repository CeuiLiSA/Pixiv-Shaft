package ceui.pixiv.shaftapi

import ceui.lisa.network.ShaftApiV2Client
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.ui.navigation.TemplateRoute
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

    private val PIXSHAFT_PRO_PATHS = setOf(
        "/v1/corpus/work",
        "/v1/tags/suggest",
        "/v1/tags/translate",
    )

    private val PIXSHAFT_MAX_PATHS = setOf(
        "/v1/discover/tag-rank",
        "/v1/discover/consistent-artists",
        "/v1/discover/conversion-works",
        "/v1/discover/single-works",
        "/v1/discover/gallery-works",
        "/v1/discover/ugoira-works",
        "/v1/discover/rising-works",
        "/v1/discover/series-works",
        "/v1/discover/novel-works",
        "/v1/corpus/tags",
        "/v1/corpus/works",
        "/v1/corpus/works/batch",
        "/v1/corpus/topic-authors",
        "/v1/corpus/topic-updates",
        "/v1/tags/related",
        "/v1/artists/directory",
        "/v1/artists/search",
    )

    /** 精确匹配单画师冷热档案 `/v1/artists/{uid}`（纯正整数 UID，不拦截 `/v1/artists/stats`）。 */
    private val PIXSHAFT_ARTIST_DETAIL_REGEX = Regex("^/v1/artists/[1-9][0-9]{0,14}$")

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

    fun routeFor(url: HttpUrl): TemplateRoute? = routeFor(url, v2Base)

    fun isProtected(url: HttpUrl): Boolean = requiredTier(url) != null

    internal fun isProtected(url: HttpUrl, v2Base: HttpUrl?): Boolean = requiredTier(url, v2Base) != null

    internal fun routeFor(url: HttpUrl, v2Base: HttpUrl?): TemplateRoute? {
        if (url.isHttps && url.host == PIXSHAFT_HOST && url.port == 443) {
            return when (url.encodedPath) {
                "/v1/discover/tag-rank" -> TemplateRoute.TAG_RANK
                "/v1/discover/consistent-artists" -> TemplateRoute.CONSISTENT_ARTISTS
                "/v1/discover/conversion-works" -> TemplateRoute.CONVERSION_WORKS
                "/v1/discover/single-works" -> TemplateRoute.SINGLE_WORKS
                "/v1/discover/gallery-works" -> TemplateRoute.GALLERY_WORKS
                "/v1/discover/ugoira-works" -> TemplateRoute.UGOIRA_WORKS
                "/v1/discover/rising-works" -> TemplateRoute.RISING_WORKS
                "/v1/discover/series-works" -> TemplateRoute.SERIES_WORKS
                "/v1/discover/novel-works" -> TemplateRoute.NOVEL_WORKS
                "/v1/corpus/work",
                "/v1/tags/suggest",
                "/v1/tags/translate" -> TemplateRoute.CORPUS_SEARCH
                "/v1/corpus/tags",
                "/v1/corpus/works/batch" -> TemplateRoute.CORPUS_LIBRARY
                "/v1/corpus/works" -> when {
                    !url.queryParameter("artist").isNullOrBlank() -> TemplateRoute.CORPUS_ARTIST_WORKS
                    !url.queryParameter("tag").isNullOrBlank() -> TemplateRoute.CORPUS_TAG_DETAIL
                    // 词库全库探索与词库关键词搜索均走 MAX 的 CORPUS_LIBRARY 门控（与客户端 gateRoute 对齐，不混入 PRO 的 CORPUS_SEARCH）。
                    else -> TemplateRoute.CORPUS_LIBRARY
                }
                "/v1/corpus/topic-authors" -> TemplateRoute.CORPUS_TOPIC_AUTHORS
                "/v1/corpus/topic-updates" -> TemplateRoute.CORPUS_TOPIC_UPDATES
                "/v1/tags/related" -> TemplateRoute.CORPUS_TAG_DETAIL
                "/v1/artists/directory",
                "/v1/artists/search" -> TemplateRoute.ARTIST_HUB
                else -> if (PIXSHAFT_ARTIST_DETAIL_REGEX.matches(url.encodedPath)) {
                    TemplateRoute.ARTIST_HUB
                } else {
                    null
                }
            }
        }
        if (v2Base == null) return null
        if (url.scheme != v2Base.scheme || url.host != v2Base.host || url.port != v2Base.port) return null
        val prefix = v2Base.encodedPath
        val path = url.encodedPath
        if (!path.startsWith(prefix)) return null
        return when (path.substring(prefix.length)) {
            "api/v1/discover/series" -> TemplateRoute.SERIES_RANK
            "api/v1/discover/wallpapers" -> TemplateRoute.WALLPAPER_RANK
            "api/v1/trending/users" -> TemplateRoute.TRENDING_ARTISTS
            "api/v1/discover/artists" ->
                if (url.queryParameter("sort") == "avg") TemplateRoute.ARTIST_AVG_RANK else null
            "api/v1/discover/most-bookmarked" -> when {
                !url.queryParameter("year").isNullOrBlank() -> TemplateRoute.YEAR_RANK
                !url.queryParameter("month").isNullOrBlank() -> TemplateRoute.MONTH_RANK
                !url.queryParameter("tag").isNullOrBlank() -> TemplateRoute.UGOIRA_RANK
                !url.queryParameter("length").isNullOrBlank() -> TemplateRoute.NOVEL_LENGTH_RANK
                else -> null
            }
            else -> null
        }
    }

    internal fun requiredTier(url: HttpUrl, v2Base: HttpUrl?): MembershipTier? {
        if (url.isHttps && url.host == PIXSHAFT_HOST && url.port == 443) {
            val path = url.encodedPath
            return when {
                path in PIXSHAFT_PRO_PATHS -> MembershipTier.PRO
                path in PIXSHAFT_MAX_PATHS || PIXSHAFT_ARTIST_DETAIL_REGEX.matches(path) -> MembershipTier.MAX
                else -> null
            }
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

/** 拦截器上报给产品/运维埋点的服务端榜单鉴权事件。 */
data class RankTicketEvent(
    val route: TemplateRoute,
    val requiredTier: MembershipTier,
    val result: Analytics.RankServerDenyResult,
    val hadTicket: Boolean,
)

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
    private val routeFor: (HttpUrl) -> TemplateRoute? = { null },
    private val onEvent: ((RankTicketEvent) -> Unit)? = null,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val required = requiredTier(request.url) ?: return chain.proceed(request)
        val source = runCatching(ticketSource)
            .onFailure { Timber.w(it, "rank ticket source unavailable") }
            .getOrNull() ?: return chain.proceed(request.withoutTicket())

        val ticket = runCatching { source.currentTicket(required) }.getOrNull()
        val response = chain.proceed(request.withTicket(ticket))
        if (requiredTier(response.request.url) == null) return response
        if (response.code == UPGRADE_REQUIRED) {
            emitEvent(request.url, required, Analytics.RankServerDenyResult.UPGRADE_REQUIRED, ticket != null)
            return response
        }
        val isForbiddenPlan = response.code == FORBIDDEN && isPlanRequired(response)
        val isPreviewDowngrade = ticket != null && response.isSuccessful &&
            response.header(RankTicketRoutes.PREVIEW_HEADER) == "1"
        val rejected = isForbiddenPlan || isPreviewDowngrade
        if (!rejected) return response

        val canRetry = request.body?.isOneShot() != true
        val renewed = if (canRetry) {
            runCatching { source.renewAfterRejection(required, ticket) }.getOrNull()
        } else {
            null
        }
        if (renewed == null || renewed == ticket) {
            emitEvent(
                url = request.url,
                required = required,
                result = if (isForbiddenPlan) {
                    Analytics.RankServerDenyResult.PLAN_REQUIRED
                } else {
                    Analytics.RankServerDenyResult.PREVIEW_DOWNGRADE
                },
                hadTicket = ticket != null,
            )
            return response
        }
        response.close()
        val retryResponse = chain.proceed(request.withTicket(renewed))
        if (requiredTier(retryResponse.request.url) == null) return retryResponse
        when {
            retryResponse.code == UPGRADE_REQUIRED ->
                emitEvent(request.url, required, Analytics.RankServerDenyResult.UPGRADE_REQUIRED, hadTicket = true)
            retryResponse.code == FORBIDDEN && isPlanRequired(retryResponse) ->
                emitEvent(request.url, required, Analytics.RankServerDenyResult.PLAN_REQUIRED, hadTicket = true)
            retryResponse.isSuccessful && retryResponse.header(RankTicketRoutes.PREVIEW_HEADER) == "1" ->
                emitEvent(request.url, required, Analytics.RankServerDenyResult.PREVIEW_DOWNGRADE, hadTicket = true)
            retryResponse.isSuccessful ->
                emitEvent(request.url, required, Analytics.RankServerDenyResult.RENEWED_OK, hadTicket = true)
        }
        return retryResponse
    }

    private fun emitEvent(
        url: HttpUrl,
        required: MembershipTier,
        result: Analytics.RankServerDenyResult,
        hadTicket: Boolean,
    ) {
        val listener = onEvent ?: return
        val route = routeFor(url) ?: return
        runCatching { listener(RankTicketEvent(route, required, result, hadTicket)) }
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
        private const val UPGRADE_REQUIRED = 426
        private const val PEEK_BYTES = 4096L

        /** 生产装配：同源付费榜单路由表 + 调用方提供的 [RankTicketSource] 懒加载缝。 */
        fun create(
            ticketSource: () -> RankTicketSource,
            onEvent: ((RankTicketEvent) -> Unit)? = null,
        ): RankTicketInterceptor = RankTicketInterceptor(
            requiredTier = RankTicketRoutes::requiredTier,
            ticketSource = ticketSource,
            routeFor = RankTicketRoutes::routeFor,
            onEvent = onEvent,
        )
    }
}
