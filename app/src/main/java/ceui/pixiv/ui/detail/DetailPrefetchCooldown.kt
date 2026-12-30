package ceui.pixiv.ui.detail

import android.os.SystemClock
import com.bumptech.glide.load.HttpException as GlideHttpException
import com.bumptech.glide.load.engine.GlideException
import java.io.IOException
import java.util.Collections
import java.util.IdentityHashMap
import javax.inject.Inject
import javax.inject.Singleton
import retrofit2.HttpException as RetrofitHttpException
import timber.log.Timber

/**
 * 详情页后台预加载的进程级 HTTP 429 熔断冷却器。
 *
 * 一旦图片通道返回 HTTP 429（Too Many Requests），立刻进入指数退避冷却
 * （60s -> 120s -> 300s），期间所有后台预加载静默让路，绝不影响前台正在浏览作品的正常加载。
 */
@Singleton
class DetailPrefetchCooldown internal constructor(
    private val clockMs: () -> Long,
) {

    @Inject
    constructor() : this(clockMs = { SystemClock.elapsedRealtime() })

    private val lock = Any()
    private var cooldownUntilMs: Long? = null
    private var consecutiveHits: Int = 0

    fun isCoolingDown(): Boolean = remainingMs() > 0L

    fun remainingMs(): Long = synchronized(lock) {
        val until = cooldownUntilMs ?: return 0L
        val remaining = until - clockMs()
        if (remaining > 0L) remaining else 0L
    }

    /** 记录一次 429 命中并进入（或维持）冷却，返回当前生效的冷却时长（毫秒）。 */
    fun recordRateLimit(): Long = synchronized(lock) {
        val now = clockMs()
        val prev = cooldownUntilMs
        // 同一轮并发请求可能同时返回 429：已处于活跃冷却期内不再重复升档，
        // 仅等本轮冷却结束后若再次撞 429 才按指数退避升档。
        if (prev != null && now < prev) {
            return prev - now
        }
        val durationMs = BACKOFF_STEPS_MS[consecutiveHits.coerceIn(0, BACKOFF_STEPS_MS.lastIndex)]
        consecutiveHits = (consecutiveHits + 1).coerceAtMost(BACKOFF_STEPS_MS.lastIndex)
        cooldownUntilMs = now + durationMs
        Timber.tag(TAG).w("HTTP 429 detected, pausing detail prefetch for %ds", durationMs / 1000L)
        durationMs
    }

    /** 冷却结束后一次真实网络预取成功，重置退避档位。 */
    fun recordSuccess() = synchronized(lock) {
        val until = cooldownUntilMs
        if (until == null || clockMs() >= until) {
            consecutiveHits = 0
            cooldownUntilMs = null
        }
    }

    companion object {
        private const val TAG = "DetailPrefetch"
        internal val BACKOFF_STEPS_MS = longArrayOf(
            60_000L,
            120_000L,
            300_000L,
        )
    }
}

/**
 * 判断一次图片加载失败是否由 HTTP 429 触发。
 *
 * 覆盖三条图片通道的异常形态：
 * - [ceui.pixiv.imageloader.ResumableOkHttpFetcher] / [ceui.pixiv.download.ParallelRangeTransfer]：
 *   抛出 `IOException("HTTP 429 ...")`
 * - [ceui.pixiv.imageloader.GlideImageFetcher]（经 `LeakSafeOkHttpUrlLoader`）：
 *   抛出 `ExecutionException(GlideException)`，根因里含 `GlideHttpException(statusCode = 429)`
 * - Retrofit 接口异常（防御性兜底）：`RetrofitHttpException(code = 429)`
 */
internal fun isHttpRateLimited(error: Throwable): Boolean {
    val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    val stack = ArrayDeque<Throwable>()
    stack.addLast(error)
    while (stack.isNotEmpty()) {
        val current = stack.removeLast()
        if (!visited.add(current)) continue
        when (current) {
            is GlideHttpException -> if (current.statusCode == HTTP_TOO_MANY_REQUESTS) return true
            is RetrofitHttpException -> if (current.code() == HTTP_TOO_MANY_REQUESTS) return true
            is IOException -> if (isHttp429Message(current.message)) return true
        }
        if (current is GlideException) {
            for (rootCause in current.rootCauses) {
                stack.addLast(rootCause)
            }
        }
        current.cause?.let { stack.addLast(it) }
    }
    return false
}

private fun isHttp429Message(message: String?): Boolean {
    if (message.isNullOrBlank()) return false
    return HTTP_429_PATTERN.containsMatchIn(message)
}

private const val HTTP_TOO_MANY_REQUESTS = 429
private val HTTP_429_PATTERN = Regex("""\bHTTP\s+429\b|\bstatus(?:\s+code)?[:=\s]+429\b""", RegexOption.IGNORE_CASE)
