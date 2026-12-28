package ceui.pixiv.safe.auth

import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response

object AuthRoutes {
    fun requiresSession(request: Request): Boolean {
        val path = request.url.encodedPath
        return path.contains("/v1/account/") ||
            path.startsWith("/v1/media/") ||
            path.startsWith("/v1/plaza/") ||
            path.startsWith("/moon/v1/settings/") ||
            path == "/v1/year-in-review" ||
            path == "/v2/history/auth/device/challenge" || path == "/v2/history/auth/first/claim" ||
            path == "/v2/history/auth/device/continuity/challenge" || path == "/v2/history/auth/device/continuity/register" ||
            path == "/v2/history/auth/resume/claim" || path == "/v2/history/auth/legacy-upgrade/claim" ||
            path == "/v2/history/auth/pair/start" || path == "/v2/history/auth/pair/claim" ||
            path == "/v2/history/auth/recovery/email/destination" ||
            path == "/v2/history/auth/recovery/email/status" || path == "/v2/history/auth/recovery/status" ||
            path == "/v2/history/auth/recovery/email/start" || path == "/v2/history/auth/recovery/email/confirm" ||
            path == "/v2/history/auth/recovery/start" || path == "/v2/history/auth/recovery/claim" ||
            path == "/v2/history/changes" || path == "/v2/history/windows" ||
            (path == "/v2/history/search" && request.method == "POST") ||
            path == "/v2/history/details" || path == "/v2/history/mutations" ||
            path == "/v2/history/work-meta/check" || path == "/v2/history/work-meta/submit" ||
            // 跨端云同步 V2（免费全量开放，走标准账号 Bearer，零配对门槛，不含第三方密钥）。
            path.startsWith("/v2/sync/") ||
            // 跨端扫码登录：已登录扫描端动作（扫码认领/授权/拒绝）严格走标准账号 Bearer；
            // 未登录目标端的 create/poll/cancel 不走 Bearer。
            path == "/v2/auth/qr/scan" ||
            path == "/v2/auth/qr/approve" ||
            path == "/v2/auth/qr/reject" ||
            path == "/v1/artlists" || path.startsWith("/v1/artlists/") ||
            path == "/v1/folders" || path.startsWith("/v1/folders/") ||
            (path.startsWith("/v1/works/") && !path.startsWith("/v1/works/harvest/")) ||
            path.startsWith("/v1/users/") ||
            path.startsWith("/v1/community/") ||
            // 推介计划与登录邀请码兑换/查询**只**收 Bearer，没有旧 HMAC 的退路：那把密钥打在
            // APK 里，谁都能替任何 uid 说话，而这条路的尽头是真的发出去几天 PRO。
            // 注意 /v1/invite-codes/validate 在登录前调用，不走 Bearer。
            path.startsWith("/v1/referral/") ||
            path == "/v1/invite-codes/redeem" ||
            path == "/v1/invite-codes/me" ||
            // 付费榜单票据同理只收 Bearer：票据就是「这个 uid 付过钱」的凭证。
            path == "/v1/entitlement/rank-ticket" ||
            path.endsWith("/v1/push/ack")
    }
}

/** Adds the current token; all 401 recovery belongs to [TokenAuthenticator]. */
class BearerInterceptor(
    private val sessions: SessionProvider,
    private val needsSession: (Request) -> Boolean = AuthRoutes::requiresSession,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!needsSession(request)) {
            return chain.proceed(request)
        }
        val path = request.url.encodedPath
        if (request.header("Authorization") != null) {
            AuthLog.debug("bearer already present path=$path")
            return chain.proceed(request)
        }

        val requestSessions = request.tag(SessionProvider::class.java) ?: sessions
        val token = requestSessions.accessTokenOrBootstrap()
        val authenticated =
            if (token.isNullOrBlank()) {
                AuthLog.warning("bearer unavailable; continuing migration fallback path=$path")
                request
            } else {
                AuthLog.debug("bearer attached path=$path")
                request
                    .newBuilder()
                    .header("Authorization", "Bearer $token")
                    .header("X-Pixshaft-Auth-Version", "2")
                    .build()
            }
        return chain.proceed(authenticated)
    }
}
