package ceui.pixiv.shaftapi

import android.os.SystemClock
import ceui.lisa.BuildConfig
import ceui.pixiv.api.Client
import ceui.pixiv.auth.AuthSessionManager
import ceui.pixiv.config.RemoteAppConfig
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.usage.EntitlementSnapshot
import ceui.pixiv.ui.usage.MembershipTier
import ceui.pixiv.ui.usage.PlanEntitlements
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import timber.log.Timber

/** [RankTicketInterceptor] 取票的接缝；实现必须线程安全，且只能在 OkHttp 线程上调用（可能阻塞）。 */
interface RankTicketSource {

    /** 当前可附带给 [required] 档位榜单的票据；本地不满足该档位（未登录 / Lite / 档位不足）或暂时拿不到时为 null。 */
    fun currentTicket(required: MembershipTier): String?

    /**
     * 服务端以 403 `plan_required` 或首屏 `X-Shaft-Rank-Preview: 1` 拒绝了 [rejected]（null = 当时没附票据）
     * 后换一张新票。本地不满足 [required]、换不到、或换回来还是同一张时返回 null —— 调用方据此决定不重试。
     */
    fun renewAfterRejection(required: MembershipTier, rejected: String?): String?
}

/**
 * 付费榜单票据的进程级缓存（契约见服务端 `src/rank-ticket.js`）。
 *
 * 缓存 {uid, 本地档位, 门控态, 订阅到期时刻, 票据, 单调时钟过期时刻}，只在本地认为「这个号能看该档位完整榜」
 * 时才去签发接口取票：
 * - 未登录、Lite（Google Play 不售卖订阅）、本地不满足目标档位（含 PRO 看 MAX 榜）且门控开着 → 直接 null，零网络；
 * - 门控被服务端关掉（`rankGateEnabled=false`）时本地对所有人放开翻页，服务端对这类 uid 同样签 `max`，
 *   所以也要取票，否则翻页会被 403；
 * - 票据有效期与退避一律按单调时钟（[SystemClock.elapsedRealtime]）与服务端 `ttlSec` 计时，免疫手机墙钟偏差与回拨；
 * - 距过期不足 [REFRESH_MARGIN_MS]、切号、本地档位 / 到期日（续费）/ 门控变化 → 单飞刷新；
 * - 取票请求通过 `AuthSessionManager.forAccount(uid)` 绑定账号并在落地前复核当前 uid，防止切号期间串号缓存；
 * - 取票失败不抛、不重试风暴：沿用尚未过期的旧票，[FAILURE_RETRY_MS] 内不再打签发接口。
 *
 * 快路径只读一个 @Volatile 字段；刷新在 [lock] 内串行，同一时刻最多一个签发请求，
 * 其余线程等它落地后直接复用结果。
 */
@Singleton
class RankTicketProvider internal constructor(
    private val entitlement: () -> EntitlementSnapshot,
    private val planExpiresAt: () -> Long?,
    private val loggedInUid: () -> Long,
    private val isLite: Boolean,
    /** 同步取票（入参为发起时的 uid）；失败直接抛（任何异常都按「暂时拿不到」处理）。 */
    private val fetchTicket: (Long) -> RankTicketResponse,
    /** 单调时钟（毫秒），用于票据有效期与退避窗口，免疫墙钟偏移。 */
    private val clock: () -> Long,
    /** 仅用于兼容未下发 `ttlSec` 的旧服务端响应。 */
    private val wallClock: () -> Long = System::currentTimeMillis,
) : RankTicketSource {

    /** [entitlements] / [remoteAppConfig] 均用 Lazy：本类随 Application 注入，构造期不能碰登录态与远程配置。 */
    @Inject
    constructor(
        entitlements: dagger.Lazy<PlanEntitlements>,
        remoteAppConfig: dagger.Lazy<RemoteAppConfig>,
    ) : this(
        entitlement = { entitlements.get().currentSnapshot() },
        planExpiresAt = { remoteAppConfig.get().nana7miPlan?.ownedExpiresAt },
        loggedInUid = { SessionManager.loggedInUid },
        isLite = BuildConfig.IS_LITE,
        fetchTicket = ::fetchFromPixshaft,
        clock = SystemClock::elapsedRealtime,
        wallClock = System::currentTimeMillis,
    )

    /** 票据归属：任一字段变化（含同档续费刷新到期日）都说明缓存不再代表当前用户的权益。 */
    private data class Scope(
        val uid: Long,
        val tier: MembershipTier,
        val rankGateEnabled: Boolean,
        val planExpiresAt: Long?,
    )

    private class Entry(
        val scope: Scope,
        val ticket: String?,
        val expiresAtMs: Long,
        /** 过了这个时刻就该刷新（成功：过期前 [REFRESH_MARGIN_MS]；失败 / 无票：退避后）。 */
        val refreshAtMs: Long,
        val fetchedAtMs: Long,
    ) {
        fun ticketAt(nowMs: Long): String? = ticket?.takeIf { nowMs < expiresAtMs }
    }

    private val lock = Any()

    @Volatile
    private var entry: Entry? = null

    override fun currentTicket(required: MembershipTier): String? {
        val scope = currentScope(required) ?: return null
        fresh(scope, clock())?.let { return it.ticketAt(clock()) }
        synchronized(lock) {
            // 排队期间可能已经有别的线程刷新过了
            fresh(scope, clock())?.let { return it.ticketAt(clock()) }
            return refreshLocked(scope, discard = null)?.ticketAt(clock())
        }
    }

    override fun renewAfterRejection(required: MembershipTier, rejected: String?): String? {
        val scope = currentScope(required) ?: return null
        synchronized(lock) {
            val now = clock()
            val current = entry?.takeIf { it.scope == scope }
            if (current != null) {
                // 并发的另一个请求已经换过票：直接用新的，不再打签发接口
                val ticket = current.ticketAt(now)
                if (ticket != null && ticket != rejected) return ticket
                // 刚换过还是被拒：再换也是同一个结论，别让拒绝变成签发接口的放大器
                if (now - current.fetchedAtMs < MIN_RENEW_INTERVAL_MS) return null
            }
            return refreshLocked(scope, discard = rejected)?.ticketAt(clock())?.takeIf { it != rejected }
        }
    }

    /** 强制作废缓存（如订阅状态在别处被确认变化）；下一次 [currentTicket] 会重新取票。 */
    fun invalidate() {
        synchronized(lock) { entry = null }
    }

    private fun fresh(scope: Scope, nowMs: Long): Entry? =
        entry?.takeIf { it.scope == scope && nowMs < it.refreshAtMs }

    private fun currentScope(required: MembershipTier): Scope? {
        if (isLite) return null
        val uid = loggedInUid()
        if (uid <= 0L) return null
        val snapshot = entitlement()
        // 与榜单页「能不能翻页」同一判据：满足目标档位（PRO 不给 MAX 榜附票），或服务端对该 uid 关掉了门控
        if (!snapshot.hasRankAccess(required)) return null
        return Scope(uid, snapshot.tier, snapshot.rankGateEnabled, planExpiresAt())
    }

    /**
     * 只在 [lock] 内调用。[discard] 是刚被服务端拒绝的票，取票失败时也不能再沿用它。
     * 若取票期间发生了切号 / 登出，丢弃本次响应且不覆盖缓存，返回 null。
     */
    private fun refreshLocked(scope: Scope, discard: String?): Entry? {
        val startedAt = clock()
        val previous = entry?.takeIf { it.scope == scope }
        val next = try {
            val response = fetchTicket(scope.uid)
            // 取票期间切号或登出：绝不把旧请求结果落到当前缓存
            if (loggedInUid() != scope.uid) return null
            val finishedAt = clock()
            val ticket = response.ticket?.takeIf { it.isNotBlank() }
            if (ticket == null) {
                // 服务端认为该号不是付费档（本地档位缓存滞后等）：不附头，稍后再问
                Entry(scope, null, 0L, finishedAt + NO_TICKET_RETRY_MS, finishedAt)
            } else {
                val ttlMs = resolveTtlMs(response)
                // 从请求发起时刻起算有效期，保守扣除本次网络往返耗时
                val expiresAt = startedAt + ttlMs
                // 票本身很短（订阅快到期）时也至少隔 MIN_REFRESH_INTERVAL_MS 再刷，但不晚于过期
                val refreshAt = maxOf(expiresAt - REFRESH_MARGIN_MS, finishedAt + MIN_REFRESH_INTERVAL_MS)
                    .coerceAtMost(expiresAt)
                Entry(scope, ticket, expiresAt, refreshAt, finishedAt)
            }
        } catch (error: Exception) {
            Timber.w(error, "rank ticket unavailable")
            if (loggedInUid() != scope.uid) return null
            val finishedAt = clock()
            val carried = previous?.takeIf { it.ticket != discard }
            Entry(scope, carried?.ticket, carried?.expiresAtMs ?: 0L, finishedAt + FAILURE_RETRY_MS, finishedAt)
        }
        entry = next
        return next
    }

    private fun resolveTtlMs(response: RankTicketResponse): Long {
        response.ttlSec?.takeIf { it > 0L }?.let { return it * 1000L }
        val wallRemaining = response.expiresAt?.let { it - wallClock() }
        if (wallRemaining != null && wallRemaining > 0L) {
            return wallRemaining.coerceAtMost(MAX_FALLBACK_TTL_MS)
        }
        return FALLBACK_TTL_MS
    }

    companion object {
        /** 距过期不足这么久就提前换票，留足时钟偏差与长列表翻页的余量。 */
        internal const val REFRESH_MARGIN_MS = 5 * 60_000L

        /** 取票失败后的退避：期间沿用未过期的旧票或不附头，不再打签发接口。 */
        internal const val FAILURE_RETRY_MS = 30_000L

        /** 服务端回「免费档」后多久再问一次（覆盖刚下单、配置缓存滞后）。 */
        internal const val NO_TICKET_RETRY_MS = 5 * 60_000L

        /** 拒绝后强制换票的最小间隔。 */
        internal const val MIN_RENEW_INTERVAL_MS = 10_000L

        internal const val MIN_REFRESH_INTERVAL_MS = 60_000L

        /** 服务端没给 ttlSec / expiresAt 时的保守有效期（契约默认 TTL 30 分钟）。 */
        internal const val FALLBACK_TTL_MS = 10 * 60_000L

        /** 兜底用墙钟差估算 TTL 时的硬上限，防止手机时钟偏慢把一张 30 分钟的票缓成数小时。 */
        internal const val MAX_FALLBACK_TTL_MS = 30 * 60_000L

        /** 签发接口整次调用的上限：它挡在榜单请求前面，宁可这一页先拿预览也不能久等。 */
        private const val FETCH_TIMEOUT_MS = 5_000L

        private fun fetchFromPixshaft(uid: Long): RankTicketResponse {
            val call = Client.pixshaft.rankTicket(AuthSessionManager.forAccount(uid))
            call.timeout().timeout(FETCH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            val response = call.execute()
            if (!response.isSuccessful) throw IOException("rank ticket HTTP ${response.code()}")
            return response.body() ?: throw IOException("rank ticket empty body")
        }
    }
}
