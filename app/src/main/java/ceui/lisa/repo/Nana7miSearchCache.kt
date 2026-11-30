package ceui.lisa.repo

import ceui.lisa.BuildConfig
import ceui.lisa.interfaces.ListShow
import ceui.pixiv.api.Client
import ceui.pixiv.nana7mi.session.BorrowSource
import ceui.pixiv.nana7mi.session.CacheLookupRequest
import ceui.pixiv.nana7mi.session.CacheStoreRequest
import ceui.pixiv.nana7mi.session.SearchCacheFillReceipt
import ceui.pixiv.nana7mi.session.SearchCacheKind
import ceui.pixiv.nana7mi.session.SearchCacheProtocol
import ceui.pixiv.session.SessionManager
import ceui.pixiv.shaftapi.Nana7miSearchCacheLookupReq
import ceui.pixiv.shaftapi.Nana7miSearchCacheLookupResp
import ceui.pixiv.shaftapi.Nana7miSearchCacheStoreReq
import ceui.pixiv.shaftapi.Nana7miSearchCacheStoreResp
import ceui.pixiv.shaftapi.PixshaftApi
import com.google.gson.Gson
import com.google.gson.JsonElement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import retrofit2.Response
import timber.log.Timber

/**
 * 借号搜索一级缓存的 PixShaft 宿主传输适配层（server: pixshaft-api `src/search-cache.js`）。
 *
 * 规范化 SHA-256 Key、TTL 分档策略、防借用凭据泄露的 `next_url` 校验及按操作粒度的不可变
 * 回填凭证（[SearchCacheFillReceipt]）均已下沉至 `pixiv-premium-session`；这里仅负责
 * Retrofit 往返、Gson 编解码与 `ListShow` 形状兜底。
 *
 * `lookup` 遇到可重试传输错误时直接上抛，由 [ceui.pixiv.nana7mi.session.BorrowedSession] 复用
 * 进程级 `retryExecutor`（仅 `requestId != null` 时重试）并做故障隔离降级为 miss；回填发完即忘。
 */
internal object Nana7miSearchCache {

    private val gson = Gson()

    data class Lookup<T>(
        val cachedPage: T?,
        val receipt: SearchCacheFillReceipt?,
    )

    /**
     * 读取缓存或向绕过接口申请一次性回填凭证。凭证交给当前页面操作实例持有，避免同 key 并发串用。
     * 传输层异常透传给 `BorrowedSession` 做有界重试与故障隔离；取消照常向上抛。
     */
    suspend fun <T : Any> lookup(
        kind: SearchCacheKind,
        key: String,
        maxAgeMs: Long,
        type: Class<T>,
        stage: String,
        request: CacheLookupRequest,
        includeSourceInBody: Boolean = false,
        keyword: String? = null,
    ): Lookup<T>? {
        val uid = request.requesterUid
        // Defense in depth: Lite does not participate in borrowed-account cache; server requires a valid uid.
        if (BuildConfig.IS_LITE || uid <= 0L) return null
        val bypassCache = request.bypassCache
        if (bypassCache && request.requestId == null) return null
        val lookupReq = Nana7miSearchCacheLookupReq(
            uid = uid,
            kind = kind.wire,
            key = key,
            maxAgeMs = maxAgeMs.takeUnless { bypassCache },
            page = request.page.wire,
            requestId = request.requestId,
            source = if (includeSourceInBody) request.source.id else null,
            app = if (includeSourceInBody) request.source.app else null,
            keyword = keyword,
        )
        val resp = requestPage(Client.pixshaft, lookupReq, request.source, bypassCache)
        if (!resp.isSuccessful) {
            Timber.tag(LOG_TAG).w("stage=%s cache=http_%d", stage, resp.code())
            return null
        }
        val body = resp.body()
        val decoded = if (bypassCache) null else decode(body, type)
        val receipt = if (decoded == null && body?.hit == false && request.requestId != null) {
            SearchCacheFillReceipt.ofOrNull(uid, body.storeToken)
        } else {
            null
        }
        Timber.tag(LOG_TAG).d(
            "stage=%s cache=%s key=%s age_ms=%s max_age_ms=%d",
            stage,
            when {
                bypassCache -> "bypass"
                decoded != null -> "hit"
                else -> "miss"
            },
            key.take(12),
            body?.ageMs?.toString() ?: "-",
            maxAgeMs,
        )
        return Lookup(decoded, receipt)
    }

    suspend fun requestPage(
        api: PixshaftApi,
        request: Nana7miSearchCacheLookupReq,
        source: BorrowSource,
        bypassCache: Boolean,
    ): Response<Nana7miSearchCacheLookupResp> =
        if (bypassCache) api.searchCacheBypassRaw(request, source.id, source.app)
        else api.searchCacheLookupRaw(request, source.id, source.app)

    /** 纯解析，方便单测：`hit != true`、没有 page、page 解析不出 [type]、列表缺失或 `next_url` 不安全都是 null。 */
    fun <T : Any> decode(body: Nana7miSearchCacheLookupResp?, type: Class<T>): T? {
        if (body?.hit != true) return null
        val page = body.page ?: return null
        if (!page.isJsonObject) return null
        val parsed = try {
            gson.fromJson(page, type)
        } catch (e: RuntimeException) {
            Timber.tag(LOG_TAG).w(e, "cache page did not parse as %s", type.simpleName)
            return null
        }
        // Mapper.apply 会遍历 getList()，null 会 NPE——服务端保证列表在，但这条路的规矩是
        // 「任何不干净的东西都算未命中」，不把它交给下游去炸。
        if (parsed is ListShow<*>) {
            if (parsed.list == null) return null
            if (!SearchCacheProtocol.isSafePixivNextUrl(parsed.nextUrl)) {
                Timber.tag(LOG_TAG).w("cache page carried an unsafe next_url")
                return null
            }
        }
        return parsed
    }

    /**
     * 回填一页。序列化在调用线程同步做（拿到结果的后台线程，几毫秒），上传扔到 IO 线程发完即忘。
     * 被拒 / 失败一律只记日志：这一页已经成功交给 UI 了，缓存的事不能反过来影响它。
     */
    fun store(
        kind: SearchCacheKind,
        key: String,
        request: CacheStoreRequest<*>,
        stage: String,
        receipt: SearchCacheFillReceipt,
        confirmBorrowedPage: (suspend () -> Boolean)? = null,
    ) {
        val uid = request.requesterUid
        if (BuildConfig.IS_LITE || !receipt.matchesRequester(uid)) return
        if (SessionManager.loggedInUid != uid) return
        val element: JsonElement = try {
            gson.toJsonTree(request.value)
        } catch (e: RuntimeException) {
            Timber.tag(LOG_TAG).w(e, "stage=%s cache_store=serialize_failed", stage)
            return
        }
        val req = Nana7miSearchCacheStoreReq(
            uid = uid,
            kind = kind.wire,
            key = key,
            page = element,
            storeToken = receipt.token,
        )
        storeScope.launch {
            try {
                if (SessionManager.loggedInUid != uid) return@launch
                val resp = submitFill(Client.pixshaft, req, confirmBorrowedPage)
                val body = resp.body()
                Timber.tag(LOG_TAG).d(
                    "stage=%s cache_store=%s key=%s reason=%s",
                    stage,
                    if (resp.isSuccessful && body?.stored == true) "stored" else "refused",
                    key.take(12),
                    body?.reason ?: resp.code().toString(),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(LOG_TAG).w(
                    "stage=%s cache_store=error error_type=%s",
                    stage,
                    e.javaClass.simpleName,
                )
            }
        }
    }

    suspend fun submitFill(
        api: PixshaftApi,
        request: Nana7miSearchCacheStoreReq,
        confirmBorrowedPage: (suspend () -> Boolean)?,
    ): Response<Nana7miSearchCacheStoreResp> {
        val response = api.searchCacheStoreRaw(request)
        val body = response.body()
        return if (response.isSuccessful && body?.stored == false &&
            body.reason == "borrow_unverified" &&
            confirmBorrowedPage?.invoke() == true
        ) {
            api.searchCacheStoreRaw(request)
        } else {
            response
        }
    }

    /** 回填上传专用：进程级、不随任何页面取消——那一页已经交给 UI，回填是发完即忘的。 */
    private val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private const val LOG_TAG = "sadadsdasdw2"
}
