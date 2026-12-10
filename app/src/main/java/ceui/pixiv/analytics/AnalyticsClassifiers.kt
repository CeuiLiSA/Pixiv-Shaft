package ceui.pixiv.analytics

import ceui.lisa.http.classifyTransportFailure
import ceui.pixiv.download.StorageSpaceGuard
import ceui.pixiv.login.PixivOAuthResult
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.recommend.DiscoverRankPolicy
import ceui.pixiv.ui.usage.MembershipTier
import com.google.gson.JsonParseException
import com.google.gson.stream.MalformedJsonException
import java.util.Locale
import retrofit2.HttpException

/**
 * 把运行时对象归到埋点的有限取值上。纯函数，单测见 `AnalyticsClassifiersTest`。
 *
 * 失败原因与 [ceui.pixiv.actions.Nana7miSearchTelemetry] 用同一套词：`http_<状态码>`、`decode_json`、
 * [classifyTransportFailure] 的 `network_*`、兜底 `unexpected`——服务端的搜索报表和 GA4 能直接对照。
 * 都沿 cause 链找：Retrofit / OkHttp / Cronet 各包一层，只看最外层会把 DNS 失败认成普通 IO。
 *
 * 只按**类型**和状态码分档，不读响应正文、不拿异常 message 当值：正文是一次性的
 * （`getHumanReadableMessage` 还要读它判 Cloudflare 拦截），message 则是无限基数。
 */
internal object AnalyticsClassifiers {

    const val UNEXPECTED = "unexpected"
    const val STORAGE_UNAVAILABLE = "storage_unavailable"

    /** 下载管线自己抛的 `IOException("HTTP 403")`：状态码只能从 message 前缀读，且只取这三位数字。 */
    private val HTTP_STATUS_IN_MESSAGE = Regex("""^HTTP (\d{3})\b""")

    /** pixiv 的 `Illust.type`：漫画和动图在 API 里也是 illust，只是 type 不同。 */
    fun contentTypeOf(illustType: String?): Analytics.ContentType = when (illustType) {
        "manga" -> Analytics.ContentType.MANGA
        "ugoira" -> Analytics.ContentType.UGOIRA
        else -> Analytics.ContentType.ILLUST
    }

    fun failureType(error: Throwable): String {
        val causes = causeChain(error)
        causes.firstNotNullOfOrNull { (it as? HttpException)?.code() }?.let { return "http_$it" }
        if (causes.any { it is JsonParseException || it is MalformedJsonException }) return "decode_json"
        return classifyTransportFailure(error)?.wire ?: UNEXPECTED
    }

    /** 单页下载失败：存储问题优先（它们也是 IOException），再看 HTTP 状态，最后落到传输层分档。 */
    fun downloadFailureReason(error: Throwable?): String {
        if (error == null) return UNEXPECTED
        if (StorageSpaceGuard.isOutOfSpace(error)) return "storage_full"
        if (causeChain(error).any { it is SecurityException }) return "storage_permission"
        HTTP_STATUS_IN_MESSAGE.find(error.message.orEmpty())?.let { return "http_${it.groupValues[1]}" }
        return failureType(error)
    }

    fun loginFailureReason(failure: PixivOAuthResult.Failure): String = when (failure) {
        is PixivOAuthResult.Failure.NetworkError -> failure.cause?.let(::failureType) ?: "network_io"
        is PixivOAuthResult.Failure.ServerRejected -> "http_${failure.httpCode}"
        is PixivOAuthResult.Failure.MissingVerifier -> "missing_verifier"
        is PixivOAuthResult.Failure.MissingCode -> "missing_code"
        else -> UNEXPECTED
    }

    /** 把实时登录态与真实订阅档位归到 4 档有限枚举（区分未登录 guest 与已登录 free）。 */
    fun currentUserTier(tier: MembershipTier, isLoggedIn: Boolean): Analytics.UserTier = when {
        !isLoggedIn -> Analytics.UserTier.GUEST
        tier == MembershipTier.MAX -> Analytics.UserTier.MAX
        tier == MembershipTier.PRO -> Analytics.UserTier.PRO
        else -> Analytics.UserTier.FREE
    }

    /**
     * 把 Intent extra 里透传的入口来源（如 `rank_gate:year_rank`、`quota_notice`、`translate_quota`）
     * 归一成有限的 `(SubscriptionEntry, TemplateRoute?)`，避免动态或伪造字符串污染 GA4 维度基数。
     */
    fun parseSubscriptionSource(
        rawEntry: String?,
        defaultEntry: Analytics.SubscriptionEntry = Analytics.SubscriptionEntry.USAGE_PAGE,
    ): Pair<Analytics.SubscriptionEntry, TemplateRoute?> {
        val trimmed = rawEntry?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (trimmed.isEmpty()) return defaultEntry to null
        if (trimmed.startsWith(RANK_GATE_ENTRY_PREFIX)) {
            val routeName = trimmed.removePrefix(RANK_GATE_ENTRY_PREFIX)
            val route = GATED_ROUTES_BY_SCREEN[routeName]
            return Analytics.SubscriptionEntry.RANK_GATE to route
        }
        return when (trimmed) {
            "usage_page" -> Analytics.SubscriptionEntry.USAGE_PAGE to null
            "quota_notice" -> Analytics.SubscriptionEntry.QUOTA_NOTICE to null
            "translate_quota" -> Analytics.SubscriptionEntry.TRANSLATE_QUOTA to null
            "referral_page" -> Analytics.SubscriptionEntry.REFERRAL_PAGE to null
            else -> defaultEntry to null
        }
    }

    /** 区分首购（subscribe）、升档（upgrade）与同档续费（renew）。 */
    fun checkoutActionOf(
        currentTier: MembershipTier,
        targetTier: MembershipTier,
    ): Analytics.CheckoutAction = when {
        currentTier == targetTier && currentTier != MembershipTier.FREE -> Analytics.CheckoutAction.RENEW
        currentTier != MembershipTier.FREE && targetTier.level > currentTier.level -> Analytics.CheckoutAction.UPGRADE
        else -> Analytics.CheckoutAction.SUBSCRIBE
    }

    /** 下单换链失败归因：优先保留三位 HTTP 状态码，其余复用统一传输层分类。 */
    fun checkoutFailureReason(httpCode: Int?, cause: Throwable?): String {
        if (httpCode != null && httpCode in 100..599) return "http_$httpCode"
        return cause?.let(::failureType) ?: UNEXPECTED
    }

    /** 推介计划服务端错误码白名单：仅放行已知有限码，防止未知文案突破 GA4 维度基数。 */
    fun referralFailureReason(code: String?, isNetwork: Boolean): String {
        val normalized = code?.trim()?.lowercase(Locale.ROOT)
        if (normalized != null && normalized in KNOWN_REFERRAL_ERRORS) return normalized
        return if (isNetwork) "network_io" else UNEXPECTED
    }

    private fun causeChain(error: Throwable): List<Throwable> =
        generateSequence(error) { current -> current.cause?.takeUnless { it === current } }
            .take(MAX_CAUSE_DEPTH)
            .toList()

    private const val MAX_CAUSE_DEPTH = 8
    private const val RANK_GATE_ENTRY_PREFIX = "rank_gate:"

    private val GATED_ROUTES_BY_SCREEN: Map<String, TemplateRoute> =
        DiscoverRankPolicy.allGatedSpecs().associate { it.route.screenName to it.route }

    private val KNOWN_REFERRAL_ERRORS: Set<String> = setOf(
        "higher_tier_active",
        "already_activated",
        "reward_expired",
        "unknown_reward",
        "unauthorized",
        "rate_limited",
        "uid_forbidden",
        "login_required",
        "referral_disabled",
        "task_disabled",
        "not_ready",
        "already_claimed",
        "budget_exhausted",
        "self_referral",
        "already_bound",
        "not_new_user",
        "unknown_code",
        "bad_code",
        "inviter_full",
    )
}
