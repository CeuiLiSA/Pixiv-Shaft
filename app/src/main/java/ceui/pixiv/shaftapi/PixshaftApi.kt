package ceui.pixiv.shaftapi

import ceui.loxia.Novel
import ceui.loxia.Tag
import ceui.loxia.User
import ceui.pixiv.api.model.AccountResponse
import ceui.pixiv.api.model.Illust
import ceui.pixiv.safe.auth.SessionProvider
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import retrofit2.Call
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query

/** Retrofit service for PixShaft API. */
interface PixshaftApi {

    /** Always HTTP 426; exercises the real upgrade prompt without gating a live feature. */
    @GET("v1/probe/upgrade-required")
    suspend fun probeUpgradeRequired(): Response<Unit>

    @GET("v1/year-in-review")
    suspend fun yearInReview(
        @retrofit2.http.Tag account: SessionProvider,
        @Query("year") year: Int? = null,
    ): Response<YearInReviewReport>

    /**
     * 冷启动配置：客户端自己决定不了的开关（服务端 `src/app-config.js`）。
     *
     * [uid] 是调用方自己的 pixiv uid，用来选灰度分桶（白名单/黑名单），不是身份凭证。
     * 未登录传 null 直接不带该参数。[flavor] 通过 Header 传 Gradle flavor（google/github），
     * 不改变旧版 `/v1/config` 的 URL 契约。服务端对 google 恒定关闭借号搜索，并且不查询/
     * 返回借号套餐。
     */
    @GET("v1/config")
    suspend fun appConfig(
        @Query("uid") uid: Long?,
        @Header("X-Shaft-Flavor") flavor: String,
    ): AppConfigResponse

    /**
     * 付费榜单票据（服务端 `src/rank-ticket.js`）：pixshaft-api 用 Ed25519 签发的短期凭证，客户端附在
     * 受保护榜单请求的 `X-Shaft-Entitlement` 头上，pixshaft-api 与 shaft-api-v2 离线验签。
     *
     * **只**认 Auth V2 Bearer（见 [ceui.pixiv.safe.auth.AuthRoutes]），不签 X-Shaft-Sign：那把 HMAC 密钥
     * 打在 APK 里，谁都能替任何 uid 说话。经 `@Tag account` 绑定到发起时的 uid，防止取票期间切号串号。
     *
     * 返回同步 [Call] 而不是 suspend：由 [RankTicketProvider] 在 OkHttp 拦截器线程里单飞阻塞调用。
     */
    @GET("v1/entitlement/rank-ticket")
    fun rankTicket(
        @retrofit2.http.Tag account: SessionProvider,
    ): Call<RankTicketResponse>

    /**
     * 应用内推送的已读回执（服务端 `src/inapp-push.js`）。
     *
     * `/v1/config` 带回来的那条推送展示过一次之后调这个，服务端记下「这个 uid 看过了」，
     * 之后任何设备、重装之后都不再下发。签名和 `/v1/account/…` 一样签请求体（见 [Client]）。
     * 幂等：重复回执是空操作；404 = 这条推送已被后台删掉，同样算「办完了」。
     */
    @POST("v1/push/ack")
    suspend fun ackInAppPush(@Body req: InAppPushAckReq): Response<InAppPushAckResp>

    /**
     * 一页「热度标签」精选插画。
     *
     * 这份内置榜以前是 APK 里 183MB 的 `assets/pixiv_prime/prime_tag_for_<sha256>.txt`
     * （压缩后仍占安装包约 19MB），点一个标签就把整包 300 条读进内存。现在数据搬到
     * pixshaft-api，App 只留 `prime_index.json` 目录（离线可渲染货架），插画按页取。
     *
     * [key] 就是老文件名里那段 sha256，仍由 index 的 `file_path` 带着。
     * 服务端 `limit` 上限 30；[PrimeTagIllustPage.next_offset] 为 null 即到底。
     */
    @GET("v1/prime/tags/{key}/illusts")
    suspend fun primeTagIllusts(
        @Path("key") key: String,
        @Query("offset") offset: Int,
        @Query("limit") limit: Int,
    ): PrimeTagIllustPage

    /**
     * 一页「大家搜过的」作品。
     *
     * 数据是 pixshaft-api 的作品库：借号搜索缓存每回填一页，服务端就把那 30 个作品拆出来、
     * 按 id 去重存进去。缓存页一天后不再当搜索结果用，作品本身留着，所以这份列表每天都在
     * 长——而服务端全程不请求 pixiv，也不消耗任何人的额度。
     *
     * [cursor] 是上一页的 [CorpusWorkPage.next_cursor]：不透明，不要自己拼；null 表示从头开始，
     * 服务端认不出来的游标也当从头开始（翻页位置而已，丢了最多重来一页）。返回 null 即到底。
     *
     * [r18] 是给服务端的**分级上限**（0 全年龄 / 1 含 R-18 / 2 含 R-18G），只用来省流量：
     * 库里一半以上是 R-18，用户关着的时候没必要下行再丢掉。最终权威仍是客户端的
     * [ceui.lisa.helper.IllustNovelFilter]，两边都过一遍。
     */
    @GET("v1/corpus/works")
    suspend fun corpusWorks(
        @Query("limit") limit: Int,
        @Query("cursor") cursor: String? = null,
        @Query("r18") r18: Int = 0,
        @Query("tag") tag: String? = null,
        @Query("tag2") tag2: String? = null,
        @Query("keyword") keyword: String? = null,
        @Query("artist") artist: Long? = null,
        @Query("kind") kind: String? = null,
        @Query("sort") sort: String? = null,
        @Query("seed") seed: Int? = null,
        @Query("ai") ai: String? = null,
        @Query("min_bookmarks") minBookmarks: Int? = null,
    ): CorpusWorkPage

    /**
     * 作品库的标签目录：每个标签 + 它背后的作品数 + 三张预览方图。
     *
     * 和「热度标签」的目录不同，这份不在 APK 里——它每天都在长（[minWorks] 以上的标签目前
     * 四千多个，热度标签是一年前策展的 202 个），所以只能来自服务端。预览图由服务端在建库
     * 时按收藏数取好，这里不需要再为每个标签单独请求。
     */
    @GET("v1/corpus/tags")
    suspend fun corpusTags(
        @Query("limit") limit: Int,
        @Query("min_works") minWorks: Int? = null,
        @Query("r18") r18: Int = 0,
    ): CorpusTagList

    @GET("v1/discover/tag-rank")
    suspend fun tagRank(
        @Query("r18") r18: Int,
        @Query("cursor") cursor: String? = null,
        @Query("limit") limit: Int = 30,
    ): TagRankPage

    @GET("v1/discover/consistent-artists")
    suspend fun consistentArtists(
        @Query("kind") kind: String = "illust",
        @Query("sort") sort: String = "p50",
        @Query("r18") r18: Int = 0,
        @Query("ai") ai: String? = null,
        @Query("min_works") minWorks: Int = 20,
        @Query("limit") limit: Int = 30,
        @Query("cursor") cursor: String? = null,
    ): ConsistentArtistsPage

    @GET("v1/discover/conversion-works")
    suspend fun conversionWorks(
        @Query("scope") scope: String = "all",
        @Query("r18") r18: Int = 0,
        @Query("ai") ai: String? = null,
        @Query("limit") limit: Int = 30,
        @Query("cursor") cursor: String? = null,
    ): ConversionWorksPage

    @GET("v1/discover/single-works")
    suspend fun singleWorks(
        @Query("scope") scope: String = "all",
        @Query("r18") r18: Int = 0,
        @Query("ai") ai: String? = null,
        @Query("limit") limit: Int = 30,
        @Query("cursor") cursor: String? = null,
    ): PageWorksPage

    @GET("v1/discover/gallery-works")
    suspend fun galleryWorks(
        @Query("tier") tier: String = "8p",
        @Query("r18") r18: Int = 0,
        @Query("ai") ai: String? = null,
        @Query("limit") limit: Int = 30,
        @Query("cursor") cursor: String? = null,
    ): PageWorksPage

    /** 精选动图榜（`GET /v1/discover/ugoira-works`，scope = `all` | `recent`）。 */
    @GET("v1/discover/ugoira-works")
    suspend fun ugoiraWorks(
        @Query("scope") scope: String = "all",
        @Query("r18") r18: Int = 0,
        @Query("ai") ai: String? = null,
        @Query("limit") limit: Int = 30,
        @Query("cursor") cursor: String? = null,
    ): PageWorksPage

    /** 新锐黑马榜（`GET /v1/discover/rising-works`，window = `30d` | `90d`）。 */
    @GET("v1/discover/rising-works")
    suspend fun risingWorks(
        @Query("window") window: String = "30d",
        @Query("r18") r18: Int = 0,
        @Query("ai") ai: String? = null,
        @Query("limit") limit: Int = 30,
        @Query("cursor") cursor: String? = null,
    ): PageWorksPage

    /** 精选连载榜（`GET /v1/discover/series-works`，kind = `manga` | `novel`，sort = `popular` | `recent`）。 */
    @GET("v1/discover/series-works")
    suspend fun seriesWorks(
        @Query("kind") kind: String = "manga",
        @Query("sort") sort: String = "popular",
        @Query("r18") r18: Int = 0,
        @Query("ai") ai: String? = null,
        @Query("limit") limit: Int = 30,
        @Query("cursor") cursor: String? = null,
    ): SeriesWorksPage

    /** 精选小说榜（`GET /v1/discover/novel-works`，length = `all` | `short` | `medium` | `long`，sort = `popular` | `recent`）。 */
    @GET("v1/discover/novel-works")
    suspend fun novelWorks(
        @Query("length") length: String = "all",
        @Query("sort") sort: String = "popular",
        @Query("r18") r18: Int = 0,
        @Query("ai") ai: String? = null,
        @Query("limit") limit: Int = 30,
        @Query("cursor") cursor: String? = null,
    ): NovelWorksPage

    /**
     * 单作品冷热点查（`GET /v1/corpus/work`）：仅作 Pixiv 官方返回 404 / 已删 / 不可见后的**串行归档兜底**，
     * 严禁与 Pixiv 官方详情接口并发调用。
     */
    @GET("v1/corpus/work")
    suspend fun corpusWork(
        @Query("kind") kind: String,
        @Query("id") id: Long,
        @Query("r18") r18: Int = 0,
    ): Response<CorpusWorkResponse>

    /**
     * 单个画师冷热 4 级档案点查（`GET /v1/artists/{uid}`）：返回含 `workspace` 作画环境的画师档案，
     * 仅在画师主页官方接口 404/已注销时做串行归档兜底。
     */
    @GET("v1/artists/{uid}")
    suspend fun artistDetail(
        @Path("uid") uid: Long,
        @Query("r18") r18: Int = 0,
        @Query("ai") ai: String? = null,
    ): Response<ArtistDetailArchiveResponse>

    /** 离线双语标签词典联想（`GET /v1/tags/suggest`，零 Pixiv 请求，支持中/繁/英→日文官方标签）。 */
    @GET("v1/tags/suggest")
    suspend fun tagSuggest(
        @Query("q") q: String,
        @Query("r18") r18: Int = 0,
        @Query("limit") limit: Int = 15,
    ): TagSuggestResponse

    /** 离线标签共现图谱推荐（`GET /v1/tags/related`，零 Pixiv 请求，R-18 严格隔离）。 */
    @GET("v1/tags/related")
    suspend fun tagRelated(
        @Query("tag") tag: String,
        @Query("r18") r18: Int = 0,
        @Query("limit") limit: Int = 16,
    ): TagRelatedResponse

    /** 离线官方标签译名批量免费查询（`POST /v1/tags/translate`，上限 100 个）。 */
    @POST("v1/tags/translate")
    suspend fun tagTranslate(
        @Body req: TagTranslateReq,
    ): TagTranslateResponse

    /**
     * 发现页 Shaft 榜单卡片的公开 SFW `square_medium` 封面候选聚合（不走 paidRankGate，
     * 避免发现页首屏触发 6 次独立榜单请求或污染付费榜单漏斗指标）。
     */
    @GET("v1/discover/rank-covers")
    suspend fun discoverRankCovers(): DiscoverRankCoversResponse

    /**
     * 画师专区（Artist Hub）全局统计、Hero 横幅图、热门题材与作画工具分桶。
     * 公开只读聚合接口，不走 paidRankGate。
     */
    @GET("v1/artists/stats")
    suspend fun artistHubStats(
        @Query("r18") r18: Int = 0,
    ): ArtistHubStatsResponse

    /**
     * 画师专区多维发现目录（融合 catalog.db 与 artist-profiles.db 离线快照）：
     * 支持 tab（all / request / prolific / series）、作品类型、排序、热门标签、作画工具、
     * 仅看可约稿、仅看完整档案、R-18 分级上限、排除 AI 与游标翻页。
     */
    @GET("v1/artists/directory")
    suspend fun artistHubDirectory(
        @Query("tab") tab: String = "all",
        @Query("kind") kind: String = "all",
        @Query("sort") sort: String = "popular",
        @Query("tag") tag: String? = null,
        @Query("tool") tool: String? = null,
        @Query("accept_request") acceptRequest: Int? = null,
        @Query("has_profile") hasProfile: Int? = null,
        @Query("r18") r18: Int = 0,
        @Query("ai") ai: String? = null,
        @Query("limit") limit: Int = 30,
        @Query("cursor") cursor: String? = null,
    ): ArtistHubDirectoryResponse

    /**
     * 画师专区站内极速检索（按 UID / 昵称 / @账号），不消耗 Pixiv 借号配额。
     */
    @GET("v1/artists/search")
    suspend fun artistHubSearch(
        @Query("q") q: String,
        @Query("accept_request") acceptRequest: Int? = null,
        @Query("r18") r18: Int = 0,
        @Query("ai") ai: String? = null,
        @Query("limit") limit: Int = 20,
        @Query("cursor") cursor: String? = null,
    ): ArtistHubSearchResponse

    @GET("v1/corpus/topic-authors")
    suspend fun corpusTopicAuthors(
        @Query("tag") tag: String,
        @Query("r18") r18: Int,
        @Query("limit") limit: Int? = null,
    ): CorpusTopicAuthors

    @POST("v1/corpus/topic-updates")
    suspend fun corpusTopicUpdates(@Body body: CorpusTopicUpdatesQuery): CorpusTopicUpdates

    // ── account backup / Nana7mi ──
    // All account calls are signed with X-Shaft-Sign by the OkHttp interceptor in
    // ClientManager (the `/v1/account/` path match). Server: src/account.js.

    /** Backup (logged-in): mail a 6-digit code to verify ownership of [email]. */
    @POST("v1/account/bind/request")
    suspend fun bindRequest(@Body body: EmailReq): EmailAck

    /** Backup: with a valid code, store the encrypted [BindConfirmReq.account]. */
    @POST("v1/account/bind/confirm")
    suspend fun bindConfirm(@Body body: BindConfirmReq): BindConfirmAck

    @POST("v1/account/online")
    suspend fun bindOnline(@Body body: BindOnlineReq): BindOnlineAck

    /**
     * Fetch one Nana7mi response. [Nana7miResponse.expired] is authoritative for
     * whether the client must refresh it. This call only fetches data; token
     * refresh remains a client-side responsibility.
     */
    @POST("v1/account/nana7mi")
    suspend fun fetchNana7miRaw(
        @Body body: Nana7miRequest,
        @Header("X-Borrow-Source") borrowSource: String? = null,
        @Header("X-Borrow-App") borrowApp: String? = null,
    ): Response<Nana7miResponse>

    /**
     * 这个号的借号额度用了多少（服务端 `src/account.js` 的两只桶）。
     *
     * 纯读接口：不借号、不动任何配额锚点——「打开用量页」不等于「开始用」，所以看多少次
     * 都不会消耗额度。和 [fetchNana7miRaw] 同一个签名信封（uid 由拦截器签，不是身份凭证）。
     */
    @POST("v1/account/nana7mi/quota")
    suspend fun fetchNana7miQuotaRaw(
        @Body body: Nana7miRequest,
    ): Response<Nana7miQuotaResponse>

    /**
     * 云翻译（服务端 `src/translate.js`）：把要翻的文本交给 PixShaft 服务器，服务器再转给它
     * 自己配置的 OpenAI 兼容上游。模型、提示词、思考参数全在服务端定，客户端**只发文本和
     * 目标语言**；按源文本字符数扣两只桶的额度，429 的形状和借号完全一样。
     * 和其它 `/v1/account/` 路由同一个签名信封（拦截器签请求体）。
     */
    @POST("v1/account/translate")
    suspend fun translateRaw(
        @Body body: TranslateRequest,
    ): Response<TranslateResponse>

    /** Explicit opt-in; old APKs continue using the JSON endpoint. */
    @retrofit2.SkipCallbackExecutor
    @retrofit2.http.Streaming
    @retrofit2.http.Headers("Accept: text/event-stream")
    @POST("v1/account/translate")
    fun translateStreamRaw(
        @Body body: TranslateRequest,
        @Header("X-Shaft-Translate-Trace") trace: String? = null,
    ): retrofit2.Call<okhttp3.ResponseBody>

    /** 云翻译额度只读接口，形状同 [fetchNana7miQuotaRaw]，多一个 `enabled`。 */
    @POST("v1/account/translate/quota")
    suspend fun fetchTranslateQuotaRaw(
        @Body body: Nana7miRequest,
    ): Response<TranslateQuotaResponse>

    /**
     * 换一条爱发电下单链接，链接里已经带好了「这是谁买的」。
     *
     * 服务端把 uid 和档位做成一段签过名的令牌，塞进下单页的 `custom_order_id` 和留言里；
     * 付完款，爱发电把订单推回服务端，令牌还在上面，套餐就自动发到这个 uid 头上。所以
     * 客户端**不要**自己去拼爱发电的 URL —— 那样拼出来的单子没有身份，只能落到后台等人工。
     *
     * [Nana7miCheckoutReq.client] 只送服务端不可能知道的东西（哪个版本、从哪个界面点进来的、
     * 什么机器）。档位、到期时间、两只桶的用量服务端自己有，它会在这一刻自己快照一份 ——
     * 让客户端复述一遍只会多出一份会漂的事实。
     */
    @POST("v1/account/afdian/checkout")
    suspend fun afdianCheckout(
        @Body body: Nana7miCheckoutReq,
    ): Response<Nana7miCheckoutResp>

    /**
     * 拿订单号认领一笔在爱发电站内直接下的单（没走本页链接、身上没有身份令牌的那种）。
     *
     * 服务端拿订单号去爱发电回查、确认已付款且没被用过，才发到这个 uid 头上。订单号本身就是
     * 凭证：27 位带时间戳，只能花一次。状态码分四种：404 没这单、409 已经有主/需要人工、
     * 503 爱发电或写库暂时不行（可重试）、400 格式不对。
     */
    @POST("v1/account/afdian/claim")
    suspend fun afdianClaim(
        @Body body: Nana7miClaimReq,
    ): Response<Nana7miClaimResp>

    /** Quarantine the exact borrowed refresh token that Pixiv rejected. */
    @POST("v1/account/nana7mi/invalid")
    suspend fun invalidateNana7mi(
        @Body body: Nana7miInvalidReq,
    ): Nana7miInvalidAck

    /**
     * Report one flow- or request-level event from the borrowed-search feature.
     *
     * Superseded by [reportNana7miSearchTelemetryBatch]; kept because installed
     * builds still have one-event-per-row telemetry queued locally.
     */
    @POST("v1/account/nana7mi/telemetry")
    suspend fun reportNana7miSearchTelemetry(
        @Body body: Nana7miSearchTelemetryReq,
        @Header("X-Borrow-Source") borrowSource: String? = null,
        @Header("X-Borrow-App") borrowApp: String? = null,
    ): Nana7miSearchTelemetryAck

    /**
     * Report one buffered flush of borrowed-search events (server cap: 50 per
     * request). Idempotent per `eventId`, exactly like the single-event route,
     * so re-sending a whole batch after a network failure is safe.
     */
    @POST("v1/account/nana7mi/telemetry/batch")
    suspend fun reportNana7miSearchTelemetryBatch(
        @Body body: Nana7miSearchTelemetryBatchReq,
        @Header("X-Borrow-Source") borrowSource: String? = null,
        @Header("X-Borrow-App") borrowApp: String? = null,
    ): Nana7miSearchTelemetryBatchAck

    /**
     * 借号搜索一级缓存（server: src/search-cache.js）。借号**之前**先问一声：命中就直接拿
     * 这一页渲染，不派发、不 renew、不打 Pixiv；未命中和从前一样。服务端不认识 Pixiv 的
     * 参数——[Nana7miSearchCacheLookupReq.key] 是客户端按「马上要发的那个请求」算出来的
     * sha256（[ceui.lisa.repo.Nana7miSearchCache]）。缓存跨用户共享：谁回填的谁都能命中；
     * miss 响应还会给一次性的 [Nana7miSearchCacheLookupResp.storeToken]，回填必须凭它。
     *
     * 任何异常（关掉了、坏了、限流）都长得和未命中一样：这条路永远不能让搜索失败。
     */
    @POST("v1/account/nana7mi/search-cache/lookup")
    suspend fun searchCacheLookupRaw(
        @Body body: Nana7miSearchCacheLookupReq,
        @Header("X-Borrow-Source") borrowSource: String? = null,
        @Header("X-Borrow-App") borrowApp: String? = null,
    ): Response<Nana7miSearchCacheLookupResp>

    /** 显式绕过一级缓存并向服务端申请一次性回填凭证；由远程能力协商门控。 */
    @POST("v1/account/nana7mi/search-cache/bypass")
    suspend fun searchCacheBypassRaw(
        @Body body: Nana7miSearchCacheLookupReq,
        @Header("X-Borrow-Source") borrowSource: String? = null,
        @Header("X-Borrow-App") borrowApp: String? = null,
    ): Response<Nana7miSearchCacheLookupResp>

    /** 借号搜索成功后凭 miss 或 bypass receipt 回填。 */
    @POST("v1/account/nana7mi/search-cache/store")
    suspend fun searchCacheStoreRaw(
        @Body body: Nana7miSearchCacheStoreReq,
    ): Response<Nana7miSearchCacheStoreResp>

    /**
     * 列表作品两阶段采集 — 阶段 1：仅上报候选作品 ID 列表（~300B），服务端纯内存 Bloom +
     * inflight 判重后返回缺失 ID 集合。请求体由 Client 拦截器签 X-Shaft-Sign。
     */
    @POST("v1/works/harvest/probe")
    suspend fun workHarvestProbe(
        @Body body: WorkHarvestProbeReq,
    ): Response<WorkHarvestProbeResp>

    /**
     * 列表作品两阶段采集 — 阶段 2：仅上传阶段 1 要求的缺失作品，经去个人态字段 + gzip 压缩后
     * 提交；X-Shaft-Sign 签 `"harvest-gzip:<sha256>"`，服务端先验签再解压。
     */
    @POST("v1/works/harvest/ingest")
    suspend fun workHarvestIngest(
        @Header("Content-Encoding") contentEncoding: String,
        @Header("X-Shaft-Body-SHA256") bodySha256: String,
        @Header("X-Shaft-Sign") signature: String,
        @Body body: okhttp3.RequestBody,
    ): Response<WorkHarvestIngestResp>

    /** Restore (login page): mail a code IF [email] has a backup ([RestoreRequestAck.found]). */
    @POST("v1/account/restore/request")
    suspend fun restoreRequest(@Body body: EmailReq): RestoreRequestAck

    /** Restore: with a valid code, hand back the stored account JSON. */
    @POST("v1/account/restore/confirm")
    suspend fun restoreConfirm(@Body body: RestoreConfirmReq): RestoreConfirmResp

    /** Backup: does this logged-in [UidReq.uid] already have a cloud backup? */
    @POST("v1/account/bind/status")
    suspend fun bindStatus(@Body body: UidReq): BindStatusResp

    /** Backup: unbind — delete this account's cloud backup. */
    @POST("v1/account/bind/delete")
    suspend fun bindDelete(@Body body: UidReq): BindDeleteAck

    // ── App 推介计划 ──────────────────────────────────────────────────────
    //
    // 这一组**只**走 Auth V2 的 Bearer（见 safe 模块的 AuthRoutes）：uid 从 token 里
    // 取，请求体里不带。别处那把旧 HMAC 是打在 APK 里的共享密钥，谁都能替任何人说话，
    // 而这条路的尽头是真的发出去几天 PRO。
    //
    // 每个写操作都顺带把整页状态回给客户端，所以领完 / 激活完不需要再拉一次。

    /**
     * 推介页要画的一切：邀请码、任务与进度、卡包、当前 PRO 到期时间。
     *
     * 每条推介路由都带 `X-Shaft-Flavor`：Lite（Play 渠道）不参加这个活动，而**那道闸
     * 必须在服务端** —— 客户端侧的入口虽然按 flavor 藏了，深链却绕得过去，而绕过去的
     * 代价是真金白银（一次有效邀请 14 天预算，换一堆 Lite 包里根本用不上的权益）。
     */
    @GET("v1/referral/state")
    suspend fun referralState(
        @Header("X-Shaft-Flavor") flavor: String,
        @Query("campaign") campaign: String? = null,
    ): Response<ReferralStateResponse>

    /** 新人绑定邀请人。一次性、不可改。 */
    @POST("v1/referral/bind")
    suspend fun referralBind(
        @Header("X-Shaft-Flavor") flavor: String,
        @Body body: ReferralBindReq,
    ): Response<ReferralActionResponse>

    /** 已达标的任务 → 卡包里的一张体验卡。 */
    @POST("v1/referral/claim")
    suspend fun referralClaim(
        @Header("X-Shaft-Flavor") flavor: String,
        @Body body: ReferralClaimReq,
    ): Response<ReferralActionResponse>

    /** 消费一张卡，PRO 天数真的到账。 */
    @POST("v1/referral/activate")
    suspend fun referralActivate(
        @Header("X-Shaft-Flavor") flavor: String,
        @Body body: ReferralActivateReq,
    ): Response<ReferralActionResponse>

    /** 内容任务投稿，等人工审核。 */
    @POST("v1/referral/submit")
    suspend fun referralSubmit(
        @Header("X-Shaft-Flavor") flavor: String,
        @Body body: ReferralSubmitReq,
    ): Response<ReferralActionResponse>

    /**
     * 活跃 / 收藏信标。
     *
     * 收藏发生在 Pixiv，pixshaft 的服务器不在那条链路上，这是它唯一能知道「这个人今天
     * 收藏过」的方式。这个 bit 只能给一个本来就有服务端流量的自然日打标记，造不出一天来。
     */
    @POST("v1/referral/activity")
    suspend fun referralActivity(
        @Header("X-Shaft-Flavor") flavor: String,
        @Body body: ReferralActivityReq,
    ): Response<Unit>

    // ── 登录邀请码 ────────────────────────────────────────────────────────
    //
    // validate 在登录前调用（无 Bearer）；redeem 与 me 强制走 Auth V2 Bearer，
    // 并通过 SessionProvider Tag 钉死到发起请求的账号。

    /** 登录前校验邀请码是否可用。不消耗次数、不需要登录态。 */
    @POST("v1/invite-codes/validate")
    suspend fun validateLoginInviteCode(
        @Header("X-Shaft-Flavor") flavor: String,
        @Body body: LoginInviteValidateReq,
    ): Response<LoginInviteValidateResponse>

    /** 登录或注册成功后兑换邀请码，直接发放 7 天 Pro 会员。 */
    @POST("v1/invite-codes/redeem")
    suspend fun redeemLoginInviteCode(
        @Header("X-Shaft-Flavor") flavor: String,
        @retrofit2.http.Tag account: SessionProvider,
        @Body body: LoginInviteRedeemReq,
    ): Response<LoginInviteRedeemResponse>

    /** 获取当前账号的专属邀请码及其带来的登录/注册统计与明细。 */
    @GET("v1/invite-codes/me")
    suspend fun myLoginInviteCode(
        @Header("X-Shaft-Flavor") flavor: String,
        @retrofit2.http.Tag account: SessionProvider,
        @Query("limit") limit: Int = 50,
        @Query("offset") offset: Int = 0,
    ): Response<LoginInviteMeResponse>
}

// ── 推介计划的线上模型 ────────────────────────────────────────────────────
//
// 每个字段都可空：这是服务端随时可能加字段的接口，解析不能因为少一个键就把整页掀了。
// 语义一律「服务端没说」，由 [ceui.pixiv.ui.referral] 里的映射决定怎么兜底。

data class ReferralStateResponse(
    val uid: Long? = null,
    val campaign: String? = null,
    val campaigns: List<String>? = null,
    /** 活动开着没有。关着时 [code] 也是 null —— 服务端不会给谁凭空生成邀请码。 */
    val enabled: Boolean? = null,
    val serverTime: Long? = null,
    /** 自己的 8 位邀请码，和可以直接分享出去的链接。 */
    val code: String? = null,
    val inviteUrl: String? = null,
    /** 我是被谁邀请的。非 null = 已经绑过，绑定入口就不该再出现。 */
    val boundTo: ReferralBoundTo? = null,
    /** 有效邀请数 / 持续活跃数 / 还没达标的 / 被标记等复核的。只有汇总，没有好友明细。 */
    val effective: Int? = null,
    val retained: Int? = null,
    val pending: Int? = null,
    val flagged: Int? = null,
    val tasks: List<ReferralTaskState>? = null,
    val rewards: List<ReferralRewardDto>? = null,
    val plan: Nana7miPlan? = null,
    /** 自己买的 / 领的那一档 PRO 到什么时候。新激活的卡从这里往后顺延。 */
    val activeUntil: Long? = null,
    val rules: ReferralRulesDto? = null,
)

data class ReferralRulesDto(
    val qualifyWindowDays: Int? = null,
    val qualifyActiveDays: Int? = null,
    val retainWindowDays: Int? = null,
    val retainActiveDays: Int? = null,
    val retainLateFromDay: Int? = null,
    val cardValidDays: Int? = null,
)

data class ReferralBoundTo(
    val inviterUid: Long? = null,
    val boundAt: Long? = null,
    /** `ok` / `flagged` / `rejected`。被拒的绑定永远不会有奖励，页面必须说出来。 */
    val reviewState: String? = null,
)

data class ReferralTaskState(
    /** `invite` / `recommend` / `tutorial` / `circle`。这个版本不认识的一律忽略。 */
    val key: String? = null,
    val days: Int? = null,
    val plan: String? = null,
    val target: Int? = null,
    val progress: Int? = null,
    /** `new` / `progress` / `pending` / `rejected` / `ready` / `claimed` */
    val status: String? = null,
    /** 这一期开着没有。关着的任务照常显示，但不能提交也不能领。 */
    val enabled: Boolean? = null,
    /** 被退回时审核员写的理由，原样显示给用户。 */
    val reviewNote: String? = null,
    val submittedUrl: String? = null,
    val submittedAt: Long? = null,
)

data class ReferralRewardDto(
    val id: Long? = null,
    val task: String? = null,
    val plan: String? = null,
    val days: Int? = null,
    val issuedAt: Long? = null,
    /** 领到手之后要在这之前激活，过期作废。 */
    val expiresAt: Long? = null,
    val activatedAt: Long? = null,
    val grantedUntil: Long? = null,
)

data class ReferralBindReq(val code: String, val campaign: String? = null, val uid: Long? = null)
data class ReferralClaimReq(val task: String, val campaign: String? = null, val uid: Long? = null)
data class ReferralActivateReq(val id: Long, val campaign: String? = null, val uid: Long? = null)
data class ReferralSubmitReq(val task: String, val url: String, val description: String, val campaign: String? = null, val uid: Long? = null)
data class ReferralActivityReq(val bookmarked: Boolean, val uid: Long)

/** 每个写操作都把整页新状态捎回来，省掉一次往返。 */
data class ReferralActionResponse(
    val state: ReferralStateResponse? = null,
    val reward: ReferralRewardDto? = null,
    val inviterUid: Long? = null,
    /** 服务端拒绝时的机器可读原因；成功时为 null。 */
    val error: String? = null,
    /** `higher_tier_active` 时服务端顺延后的卡片有效期。 */
    val expiresAt: Long? = null,
)

// ── 登录邀请码的线上模型 ──────────────────────────────────────────────────

data class LoginInviteValidateReq(val code: String)

data class LoginInviteValidateResponse(
    val valid: Boolean? = null,
    val code: String? = null,
    val plan: String? = null,
    val days: Int? = null,
    val error: String? = null,
)

data class LoginInviteRedeemReq(
    val code: String,
    val entryType: String = "login",
    val uid: Long? = null,
)

data class LoginInviteRedeemResponse(
    val redeemed: Boolean? = null,
    val code: String? = null,
    val inviterUid: Long? = null,
    val entryType: String? = null,
    val grantedPlan: String? = null,
    val days: Int? = null,
    val grantedUntil: Long? = null,
    val redeemedAt: Long? = null,
    val plan: Nana7miPlan? = null,
    val error: String? = null,
)

data class LoginInviteStatsDto(
    val total: Int? = null,
    val login: Int? = null,
    val signup: Int? = null,
)

data class LoginInviteBoundDto(
    val code: String? = null,
    val inviterUid: Long? = null,
    val entryType: String? = null,
    val plan: String? = null,
    val days: Int? = null,
    val grantedUntil: Long? = null,
    val redeemedAt: Long? = null,
)

data class LoginInviteRecordDto(
    val uid: Long? = null,
    val name: String? = null,
    val entryType: String? = null,
    val plan: String? = null,
    val days: Int? = null,
    val redeemedAt: Long? = null,
)

data class LoginInviteMeResponse(
    val uid: Long? = null,
    val code: String? = null,
    val disabled: Boolean? = null,
    val status: String? = null,
    val plan: String? = null,
    val days: Int? = null,
    val maxUses: Int? = null,
    val usedCount: Int? = null,
    val stats: LoginInviteStatsDto? = null,
    val bound: LoginInviteBoundDto? = null,
    val records: List<LoginInviteRecordDto>? = null,
    val totalRecords: Int? = null,
    val hasMore: Boolean? = null,
    val serverTime: Long? = null,
    val error: String? = null,
)

/**
 * 一页 Prime 标签插画。[illusts] 是快照里 pixiv 原样的作品对象，和实时搜索结果同一个模型；
 * [next_offset] 是下一页游标，null = 该标签已翻完。
 */
/**
 * 一页作品库。游标分页：库是六位数条目且每天在长，offset 翻到深处要先走完前面所有条目，
 * 游标则是「上一页最后一条的位置」，第 200 页和第 1 页一样快。
 */
/**
 * 标签目录一页。服务端只回有预览图的标签，所以不会出现点进去空空如也的货架。
 *
 * [preview] = true：未持有有效榜单票据，服务端只回了预览条数（见 [RankTicketResponse]）。
 */
data class CorpusTagList(
    val tags: List<CorpusTag> = emptyList(),
    val preview: Boolean? = null,
)

/** [preview] = true：未持有有效榜单票据，服务端截断成预览页并把 [next_cursor] 置 null。 */
data class TagRankPage(
    val tags: List<CorpusTag> = emptyList(),
    val next_cursor: String? = null,
    val preview: Boolean? = null,
)

/**
 * 「无废片 / 中位数实力画师榜」（`GET /v1/discover/consistent-artists`）。
 * [preview] = true 时未持 MAX 票据，服务端只回前 15 条并把 [next_cursor] 置 null。
 */
data class ConsistentArtistsPage(
    val kind: String = "illust",
    val sort: String = "p50",
    val r18: Int = 0,
    val ai: String? = null,
    val min_works: Int = 20,
    val total: Int = 0,
    val limit: Int = 0,
    val built_at: Long = 0L,
    val next_cursor: String? = null,
    val preview: Boolean? = null,
    val user_previews: List<ConsistentArtistPreview> = emptyList(),
)

data class ConsistentArtistPreview(
    val user: User? = null,
    val illusts: List<Illust> = emptyList(),
    val novels: List<Novel> = emptyList(),
    val is_muted: Boolean = false,
    val stats: ConsistentArtistStats? = null,
    val badge_text: String? = null,
)

data class ConsistentArtistStats(
    val work_count: Int = 0,
    val p50_bookmarks: Int = 0,
    val p25_bookmarks: Int = 0,
    val avg_bookmarks: Int = 0,
    val total_bookmarks: Long = 0L,
    val hit_threshold: Int = 0,
    val hit_count: Int = 0,
    val hit_rate: Double = 0.0,
    val consistency_score: Double = 0.0,
)

/**
 * 「高收藏率榜」（`GET /v1/discover/conversion-works`）。
 * [preview] = true 时未持 MAX 票据，服务端只回前 20 条并把 [next_cursor] 置 null。
 */
data class ConversionWorksPage(
    val scope: String = "all",
    val r18: Int = 0,
    val ai: String? = null,
    val total: Int = 0,
    val limit: Int = 0,
    val built_at: Long = 0L,
    val window_start: Long = 0L,
    val prior_ratio: Double = 0.0,
    val next_cursor: String? = null,
    val preview: Boolean? = null,
    val items: List<ConversionWorkItem> = emptyList(),
)

data class ConversionWorkItem(
    val target_id: Long = 0L,
    val position: Int = 0,
    val score: Double = 0.0,
    val conversion_index: Double = 0.0,
    val viewers: Int = 0,
    val views: Int = 0,
    val net_bookmarks: Int = 0,
    val repeat_views: Double = 0.0,
    val pixiv_bookmarks: Int = 0,
    val pixiv_views: Int = 0,
    val pixiv_bookmark_rate: Double = 0.0,
    val badge_text: String? = null,
    val bean: Illust? = null,
)

/**
 * 「精品单图完稿榜」（`/v1/discover/single-works`）与「神仙图集榜」（`/v1/discover/gallery-works`）。
 * [preview] = true 时未持 MAX 票据，服务端只回前 20 条并把 [next_cursor] 置 null。
 */
data class PageWorksPage(
    val scope: String? = null,
    val tier: String? = null,
    val window: String? = null,
    val r18: Int = 0,
    val ai: String? = null,
    val total: Int = 0,
    val limit: Int = 0,
    val built_at: Long = 0L,
    val next_cursor: String? = null,
    val preview: Boolean? = null,
    val items: List<PageWorkItem> = emptyList(),
)

data class PageWorkItem(
    val target_id: Long = 0L,
    val position: Int = 0,
    val page_count: Int = 1,
    val pixiv_bookmarks: Int = 0,
    val work_type: String = "illust",
    val badge_text: String? = null,
    val bean: Illust? = null,
)

/** 精选连载榜分页（`GET /v1/discover/series-works`）。 */
data class SeriesWorksPage(
    val kind: String = "manga",
    val sort: String = "popular",
    val r18: Int = 0,
    val ai: String? = null,
    val total: Int = 0,
    val limit: Int = 0,
    val built_at: Long = 0L,
    val next_cursor: String? = null,
    val preview: Boolean? = null,
    val items: List<SeriesWorkItem> = emptyList(),
)

data class SeriesWorkItem(
    val series_id: Long = 0L,
    val kind: String = "manga",
    val position: Int = 0,
    val title: String = "",
    val user: User? = null,
    val work_count: Int = 0,
    val total_bookmarks: Int = 0,
    val avg_bookmarks: Int = 0,
    val max_bookmarks: Int = 0,
    val latest_work_at: Long = 0L,
    val cover_work_id: Long = 0L,
    val badge_text: String? = null,
    val bean: JsonElement? = null,
)

/** 精选小说榜分页（`GET /v1/discover/novel-works`）。 */
data class NovelWorksPage(
    val length: String = "all",
    val sort: String = "popular",
    val r18: Int = 0,
    val ai: String? = null,
    val total: Int = 0,
    val limit: Int = 0,
    val built_at: Long = 0L,
    val next_cursor: String? = null,
    val preview: Boolean? = null,
    val items: List<NovelWorkItem> = emptyList(),
)

data class NovelWorkItem(
    val target_id: Long = 0L,
    val position: Int = 0,
    val text_length: Int = 0,
    val pixiv_bookmarks: Int = 0,
    val series_id: Long? = null,
    val badge_text: String? = null,
    val bean: Novel? = null,
)

/** 单作品归档点查（`GET /v1/corpus/work`）。 */
data class CorpusWorkResponse(
    val ok: Boolean = false,
    val source: String? = null,
    val kind: String? = null,
    val work: JsonElement? = null,
)

/** 单画师 4 级冷热归档点查（`GET /v1/artists/{uid}`）。 */
data class ArtistDetailArchiveResponse(
    val ok: Boolean = false,
    val source: String? = null,
    val artist: ArtistHubItem? = null,
)

/** 离线标签词典联想（`GET /v1/tags/suggest`）。 */
data class TagSuggestResponse(
    val ok: Boolean = false,
    val q: String = "",
    val r18: Int = 0,
    val built_at: Long = 0L,
    val items: List<TagGraphItem> = emptyList(),
)

data class TagGraphItem(
    val name: String = "",
    val translated_name: String? = null,
    val aliases: List<String> = emptyList(),
    val work_count: Int = 0,
    val preview: List<String> = emptyList(),
    val match_type: String? = null,
)

/** 离线标签共现图谱推荐（`GET /v1/tags/related`）。 */
data class TagRelatedResponse(
    val ok: Boolean = false,
    val tag: String = "",
    val resolved_tag: String? = null,
    val translated_name: String? = null,
    val work_count: Int = 0,
    val r18: Int = 0,
    val built_at: Long = 0L,
    val related: List<TagGraphRelatedItem> = emptyList(),
)

data class TagGraphRelatedItem(
    val name: String = "",
    val translated_name: String? = null,
    val aliases: List<String> = emptyList(),
    val work_count: Int = 0,
    val preview: List<String> = emptyList(),
    val co_count: Int = 0,
    val score: Double = 0.0,
)

/** 离线官方标签译名批量查询（`POST /v1/tags/translate`）。 */
data class TagTranslateReq(
    val tags: List<String>,
    val r18: Int = 0,
)

data class TagTranslateResponse(
    val ok: Boolean = false,
    val r18: Int = 0,
    val built_at: Long = 0L,
    val matched: Int = 0,
    val translations: Map<String, String> = emptyMap(),
)

/**
 * 发现页 Shaft 榜单卡片的 SFW `square_medium` 封面聚合响应（pixshaft-api `/v1/discover/rank-covers`
 * 与 shaft-api-v2 `/api/v1/discover/rank-covers` 共用同一契约）。
 */
data class DiscoverRankCoversResponse(
    val computed_at: Long = 0L,
    val covers: Map<String, List<DiscoverRankCoverItem?>?>? = null,
)

data class DiscoverRankCoverItem(
    val id: Long = 0L,
    val user_id: Long = 0L,
    val square_medium: String? = null,
    val ai_type: Int = 0,
)

/** 画师专区（`GET /v1/artists/stats`）顶部 Hero 与分桶元数据。 */
data class ArtistHubStatsResponse(
    val ok: Boolean = false,
    val built_at: Long = 0L,
    val total_artists: Int = 0,
    val corpus_total_artists: Int = 0,
    val profiled_artists: Int = 0,
    val accept_request_artists: Int = 0,
    val series_artists: Int = 0,
    val prolific_artists: Int = 0,
    val hero_banners: List<String> = emptyList(),
    val tool_buckets: List<ArtistHubToolBucket> = emptyList(),
    val hot_tags: List<ArtistHubHotTag> = emptyList(),
)

data class ArtistHubToolBucket(
    val key: String = "",
    val label: String = "",
    val count: Int = 0,
)

data class ArtistHubHotTag(
    val name: String = "",
    val artist_count: Int = 0,
    val request_count: Int = 0,
)

/** 画师专区目录分页（`GET /v1/artists/directory`）。 */
data class ArtistHubDirectoryResponse(
    val tab: String = "all",
    val kind: String = "all",
    val sort: String = "popular",
    val tag: String? = null,
    val tool: String? = null,
    val accept_request: Boolean = false,
    val has_profile: Boolean = false,
    val r18: Int = 0,
    val ai: String? = null,
    val total: Int = 0,
    val limit: Int = 20,
    val built_at: Long = 0L,
    val next_cursor: String? = null,
    val preview: Boolean? = null,
    val artists: List<ArtistHubItem> = emptyList(),
)

/** 画师专区搜索分页（`GET /v1/artists/search`）。 */
data class ArtistHubSearchResponse(
    val q: String = "",
    val accept_request: Boolean = false,
    val r18: Int = 0,
    val ai: String? = null,
    val total: Int = 0,
    val limit: Int = 20,
    val built_at: Long = 0L,
    val next_cursor: String? = null,
    val artists: List<ArtistHubItem> = emptyList(),
)

data class ArtistHubItem(
    val user: User? = null,
    val illusts: List<Illust> = emptyList(),
    val novels: List<Novel> = emptyList(),
    val profile: ArtistHubProfile? = null,
    val workspace: Map<String, String>? = null,
    val stats: ArtistHubArtistStats? = null,
    val top_tags: List<String> = emptyList(),
    val badge_text: String? = null,
)

data class ArtistHubProfile(
    val has_profile: Boolean = false,
    val is_accept_request: Boolean = false,
    val is_premium: Boolean = false,
    val background_image_url: String? = null,
    val comment_snippet: String? = null,
    val twitter_url: String? = null,
    val webpage: String? = null,
    val tool: String? = null,
    val tool_group: String? = null,
    val tablet: String? = null,
    val total_illusts: Int = 0,
    val total_manga: Int = 0,
    val total_novels: Int = 0,
    val total_follow_users: Int = 0,
    val illust_series: Int = 0,
    val novel_series: Int = 0,
)

data class ArtistHubArtistStats(
    val corpus_works: Int = 0,
    val corpus_illusts: Int = 0,
    val corpus_novels: Int = 0,
    val total_bookmarks: Long = 0L,
    val p50_bookmarks: Int = 0,
    val max_bookmarks: Int = 0,
    val latest_work_at: Long? = null,
)

/**
 * `GET /v1/entitlement/rank-ticket`。[tier] 是服务端认的 owned 档位（free / pro / max）；
 * FREE 时 [ticket] 与 [expiresAt] 为 null。[expiresAt] 是服务端 epoch 毫秒，[ttlSec] 是
 * 服务端算好的剩余秒数（免受客户端墙钟偏差影响）。
 */
data class RankTicketResponse(
    val ticket: String? = null,
    val tier: String = PLAN_FREE,
    val expiresAt: Long? = null,
    val ttlSec: Long? = null,
)

data class CorpusTag(
    val name: String = "",
    val count: Int = 0,
    val preview: List<String> = emptyList(),
)

data class CorpusWorkPage(
    val illusts: List<Illust> = emptyList(),
    val novels: List<Novel>? = null,
    val limit: Int = 0,
    val next_cursor: String? = null,
    val preview: Boolean? = null,
) {
    /** Gson 反射在服务端省略 `illusts`（如 `kind=novel`）时会写入 null，需经此读取。 */
    @Suppress("USELESS_ELVIS")
    fun safeIllusts(): List<Illust> = illusts ?: emptyList()

    fun safeNovels(): List<Novel> = novels.orEmpty()
}

data class CorpusTopicAuthors(
    val authors: List<ceui.pixiv.api.model.UserPreview> = emptyList(),
    val pending: Boolean = false,
    val incomplete: Boolean = false,
)

data class CorpusTopicUpdatesQuery(
    val tags: List<String>,
    val r18: Int,
    val limit: Int? = null,
    val excludeAi: Boolean? = null,
    val seed: Int? = null,
)

data class CorpusTopicUpdates(
    val illusts: List<Illust> = emptyList(),
    val pending: Boolean = false,
    val incomplete: Boolean = false,
)

data class PrimeTagIllustPage(
    val key: String = "",
    val tag: Tag? = null,
    val total: Int = 0,
    val offset: Int = 0,
    val limit: Int = 0,
    val illusts: List<Illust> = emptyList(),
    val next_offset: Int? = null,
)

/**
 * 服务端基础配置。业务开关可空：字段缺失表示「服务端没意见」，客户端保留上一次已知值。
 * 协议能力是例外：缺失就代表老服务端，必须按 false 处理，具体见 [nana7miRequestIdEnabled]。
 */
data class AppConfigResponse(
    val uid: Long? = null,
    val nana7miSearchEnabled: Boolean? = null,
    /**
     * 服务端是否接受 Nana7mi 请求体里的 `requestId`。缺失表示老服务端，客户端必须省略该字段，
     * 因为旧版 `/v1/account/nana7mi` 对 `{ uid }` 之外的字段会直接 400。
     */
    val nana7miRequestIdEnabled: Boolean? = null,
    /**
     * 服务端是否开启借号搜索绕过一级缓存能力（`/v1/account/nana7mi/search-cache/bypass`）。
     * 缺失表示老服务端或暂未开放，客户端 fail-closed 不暴露绕过入口。
     */
    val nana7miSearchCacheBypassEnabled: Boolean? = null,
    /**
     * 服务端是否接受 Nana7mi 请求体里的来源字段（`source`/`app`、遥测 `borrowSource`/`borrowApp`）。
     * 缺失表示老服务端，客户端仅通过 HTTP 头携带来源，不在严格校验的 JSON 请求体里附加额外键。
     */
    val nana7miSourceEnabled: Boolean? = null,
    /**
     * 这个 uid 的订阅档位。**只有带签名的请求才拿得到**（见 [Client] 里的签名拦截器）——
     * 这条路由本身是公开的，档位却是「谁在付钱、付到哪天」，不能让任何人拿 uid 就查。
     * 没带签名、未登录、或服务端查不到，都是 null；null 是「不知道」，不是「免费用户」。
     */
    val plan: Nana7miPlan? = null,
    /**
     * 这次冷启动要给他看的那条应用内推送；null = 没有（或没签名 / Lite / 服务端查失败）。
     * 服务端一次只给**一条**、且只给没回执过的，所以这里永远不会是一个列表。
     */
    val push: InAppPush? = null,
    /**
     * 服务端的云翻译代理开着（总开关 + 上游已配置）。缺失 = 老服务端，客户端保留上次答案
     * （默认关）——没被宣告过的路由不去打。
     */
    val cloudTranslateEnabled: Boolean? = null,
    /** 云翻译当前用的厂商和模型全名（「OpenAI · gpt-5.4-mini」），功能关着时为 null。纯展示。 */
    val cloudTranslateEngine: CloudTranslateEngine? = null,
    /**
     * App 推介计划开着。缺失 = 老服务端，客户端保留上次答案（默认关）——入口通向的是
     * 发真 PRO 天数的活动，不能因为「没被宣告过」就默认亮着。
     */
    val referralEnabled: Boolean? = null,
    /**
     * 发现页自建榜单的客户端分级预览门控开关。缺省（老服务端未下发）保持默认开，
     * 仅在服务端显式返回 `false` 时紧急关停，不改动任何榜单 API 协议。
     */
    val rankGateEnabled: Boolean? = null,
    val historyV2Enabled: Boolean? = null,
    val historyDeviceEnrollmentEnabled: Boolean? = null,
    val historyFirstDeviceEnrollmentEnabled: Boolean? = null,
    val historyLegacyUpgradeEnabled: Boolean? = null,
    val historyRecoveryEnabled: Boolean? = null,
    val historyRecoveryEmailEnabled: Boolean? = null,
    /** 列表作品元数据两阶段采集的远程开关与阈值；老服务端缺失时客户端默认保持关闭。 */
    val workHarvest: WorkHarvestConfig? = null,
    val serverTime: Long? = null,
)

data class WorkHarvestConfig(
    val enabled: Boolean = false,
    val minIllustBookmarks: Int = 0,
    val minNovelBookmarks: Int = 0,
    val lowSampleRate: Double = 1.0,
    val probeBatchSize: Int = 150,
    val ingestBatchSize: Int = 50,
)

data class WorkHarvestProbeReq(
    val illust: List<Long> = emptyList(),
    val novel: List<Long> = emptyList(),
    val user: List<Long> = emptyList(),
    val user_detail: List<Long> = emptyList(),
)

data class WorkHarvestWant(
    val illust: List<Long>? = null,
    val novel: List<Long>? = null,
    val user: List<Long>? = null,
    val user_detail: List<Long>? = null,
)

data class WorkHarvestProbeResp(
    val ok: Boolean = false,
    val want: WorkHarvestWant? = null,
    val paused: String? = null,
)

data class WorkHarvestIngestResp(
    val ok: Boolean = false,
    val accepted: Int = 0,
    val deduped: Int = 0,
    val invalid: Int = 0,
    val paused: String? = null,
)

/** 服务端 `translateEngine()`：可以给用户看的两样东西，没有 key、没有地址。 */
data class CloudTranslateEngine(
    val vendor: String? = null,
    val model: String? = null,
    /** 服务端配置的后备引擎；旧服务端不返回，实际响应只返回本次使用的引擎。 */
    val fallback: CloudTranslateEngine? = null,
) {
    /** 「OpenAI · gpt-5.4-mini」；两样都缺就 null，调用方别画一个空标签。 */
    val display: String?
        get() {
            val primary = name ?: return fallback?.name
            return fallback?.name?.let { "$primary → $it" } ?: primary
        }

    private val name: String?
        get() = listOfNotNull(vendor?.takeIf { it.isNotBlank() }, model?.takeIf { it.isNotBlank() })
            .takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

/**
 * 后台写的一条应用内推送（pixshaft-api 控制台「应用内推送」tab）。
 *
 * 每个字段都可空：这是服务端随 `/v1/config` 捎带的，解析不能因为少个字段就把整份配置
 * 掀了。[id] 是回执和「本地已看」的键，缺了它这条推送就没法去重，直接不展示。
 */
data class InAppPush(
    val id: Long? = null,
    val title: String? = null,
    val body: String? = null,
    /** 按钮文案；null 用默认的「去看看」。只有 [actionUrl] 非空时才有按钮。 */
    val actionLabel: String? = null,
    /** `https://…`（能在 app 内处理的 pixiv 链接就在 app 内开，否则 Custom Tab）、`pixiv://…` 或 `shaftintent://…`。 */
    val actionUrl: String? = null,
    /** `paid` / `pro` / `max` / `all` —— 服务端已经按它筛过，客户端只是原样带着。 */
    val audience: String? = null,
    val startsAt: Long? = null,
    val endsAt: Long? = null,
)

data class InAppPushAckReq(val uid: Long, val id: Long)

data class InAppPushAckResp(val ok: Boolean = false, val first: Boolean? = null)

/**
 * 发一条已读回执。返回「是否已了结」：2xx 和任何 4xx 都算了结（400/404 重发多少次结果
 * 都一样），只有 5xx / 网络错误才返回 false 让调用方下次再补。永不抛（取消除外）。
 */
suspend fun PixshaftApi.acknowledgeInAppPush(uid: Long, id: Long): Boolean {
    if (uid <= 0L || id <= 0L) return true
    return try {
        val response = ackInAppPush(InAppPushAckReq(uid, id))
        response.isSuccessful || response.code() in 400..499
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Exception) {
        false
    }
}

/**
 * 服务端算额度时按的档位。
 *
 * 两组字段回答的是两个不同的问题，别混：
 *  - [key] / [multiplier] / [expiresAt] —— **按什么计量**，和额度接口里的 `max` 永远一致；
 *  - [owned] / [ownedExpiresAt] —— **他真的买了什么**。
 *
 * 试运营期间服务端会给所有人一个下限（`NANA7MI_PLAN_FLOOR`），这时没付过钱的人 [key]
 * 也是 `max`，[source] 为 `trial`。**付费页要高亮哪一档看 [owned]**，拿 [key] 去高亮
 * 会把一个没付钱的人显示成 Max 订户。
 *
 * 每个字段都可空：老服务端不带 = 没意见，照仓库既有约定处理，不能把 null 当成 free。
 */
data class Nana7miPlan(
    /** `free` / `pro` / `max` —— 按什么计量。 */
    val key: String? = null,
    val label: String? = null,
    val multiplier: Int? = null,
    /** 计量档位的到期时间；试运营给的档没有到期日（运营开关），这里是 null。 */
    val expiresAt: Long? = null,
    /** `free` / `subscription` / `trial` —— 这一档是怎么来的。 */
    val source: String? = null,
    /** 他真的买了什么。判断升降档、付费页高亮都看这个。 */
    val owned: String? = null,
    /** 他买的那一档的到期时间。 */
    val ownedExpiresAt: Long? = null,
) {
    /** 真金白银买过、且还在有效期内。试运营白给的不算。 */
    val isPaid: Boolean
        get() = owned != null && owned != PLAN_FREE

    /**
     * 侧边栏那颗徽章上印什么；免费、未知、以及**这个版本还不认识的新档位**都不印。
     *
     * 只认写死的两档而不是直接用服务端的 [label]：这串字要塞进侧边栏用户名旁边，服务端
     * 哪天给个长名字就会把用户名挤没。不认识的新档位宁可不显示 —— 少一颗徽章是小事，
     * 版式塌了是大事，而且「免费什么都不展示」本来就是默认行为。
     */
    val badgeLabel: String?
        get() = when (owned) {
            PLAN_PRO -> "PRO"
            PLAN_MAX -> "MAX"
            else -> null
        }

    /**
     * 他**买的那一档**叫什么、是几倍。UI 上凡是说「当前方案」的地方都用它。
     *
     * [key]/[label]/[multiplier] 说的是「按什么计量」，试运营期间服务端会把所有人抬上去，
     * 拿那组去写「当前方案」会告诉一个没付钱的人他买了 Max。
     *
     * 计量档位正好就是他买的那档时（也就是没有试运营抬高时），直接用服务端给的名字和倍率
     * —— 服务端才是权威，客户端不该自己猜。只有两者不一致时才落到本地这张表上，它是为了
     * 「试运营期间也要如实说出他买的是什么」而存在的，不是第二份真相。
     */
    val ownedDisplay: Pair<String, Int>?
        get() {
            if (owned != null && owned == key && label != null && multiplier != null) {
                return label to multiplier
            }
            return when (owned) {
                PLAN_FREE -> "Free" to 1
                PLAN_PRO -> "Pro" to 5
                PLAN_MAX -> "Max" to 20
                else -> null
            }
        }
}

const val PLAN_FREE = "free"
const val PLAN_PRO = "pro"
const val PLAN_MAX = "max"

data class EmailReq(val email: String)

data class EmailAck(val ok: Boolean = false)

data class BindConfirmReq(
    val email: String,
    val code: String,
    val account: AccountResponse,
)

/**
 * @param premiumAgeMs 距离本机上一次**真去 pixiv 读**这个号的会员状态过了多久（毫秒），
 *   读不出来就省略。服务端拿它减自己的钟，算出这份 is_premium 是什么时候看到的。
 *
 *   传时长而不是时间戳，是因为设备的墙钟不可信（同样的理由让服务端的额度窗口也不敢用
 *   客户端时间）：一台钟快一天的手机报个绝对时间，会显得比任何证据都新。时长走开机后的
 *   单调钟，改时区、NTP 校正、用户手动改表都不影响它。
 *
 *   服务端只在**这个号被借号方发现不是会员之后**才看这一项：那之后只有比那次拒绝更晚的
 *   观测才能把号放回池子，光把同一份上报重发一遍不行——「登录时冻结的 is_premium 一遍遍
 *   重报」正是这个 bug 的成因。老版本不带这个字段＝未知，不会因此掉出池子，只是被拒过的
 *   号要等下一次真读到会员状态才回得来。
 */
data class BindOnlineReq(
    val uid: Long,
    val account: AccountResponse,
    val premiumAgeMs: Long? = null,
    val source: String? = null,
)

data class BindConfirmAck(
    val ok: Boolean = false,
    val uid: Long? = null,
)

data class BindOnlineAck(
    val ok: Boolean = false,
    val uid: Long? = null,
)

data class Nana7miRequest(
    val uid: Long,
    /** 与缓存 lookup / 请求遥测共用；重试或缓存回退不会再开一笔搜索费用。 */
    val requestId: String? = null,
    /** 借号发起方标识（如 `shaft-github-release`）；仅在服务端宣告 `nana7miSourceEnabled` 时写入请求体。 */
    val source: String? = null,
    /** 归属应用名（Shaft 各渠道统一为 `shaft`）；与 [source] 成对发送。 */
    val app: String? = null,
)

/**
 * @param months 只是下单页上月数选择器的预填值，不是承诺 —— 买家在爱发电那边还能改，
 *   最后发几个月按订单回来的实际月数算。
 */
data class Nana7miCheckoutReq(
    val uid: Long,
    val plan: String,
    val months: Int = 1,
    val client: Nana7miCheckoutClient? = null,
)

/** 服务端不可能自己知道的那几样。全部可空：少一样也不该让下单失败。 */
data class Nana7miCheckoutClient(
    val appVersion: String? = null,
    val versionCode: Int? = null,
    /** 从哪个界面点进来的，例如 `usage_page`。用来分辨「主动来买」和「被额度挡住才来买」。 */
    val entry: String? = null,
    val device: String? = null,
    val locale: String? = null,
    val android: String? = null,
)

data class Nana7miCheckoutResp(
    val url: String? = null,
    val plan: String? = null,
    val months: Int? = null,
    val uid: Long? = null,
)

data class Nana7miClaimReq(
    val uid: Long,
    val outTradeNo: String,
)

data class Nana7miClaimResp(
    val ok: Boolean? = null,
    val error: String? = null,
    val plan: Nana7miPlan? = null,
    val alreadyFulfilled: Boolean? = null,
)

/**
 * 认领的结果，每一种都对应一句不同的话；只有 [Retry] 值得让用户再按一次。
 */
sealed class Nana7miClaimResult {
    /** 到账了（或者这单本来就是他的、早就到账了）。[plan] 是服务端此刻认的档位。 */
    data class Success(val plan: Nana7miPlan?) : Nana7miClaimResult()

    /** 404：爱发电不认识这个单号。 */
    data object NotFound : Nana7miClaimResult()

    /** 409 already_claimed：这单已经归别人 / 已经花掉了。 */
    data object Taken : Nana7miClaimResult()

    /** 409 grant_refused：服务端知道这单是谁的但拒绝自动发（降级、¥0 单）—— 要人工。 */
    data object Refused : Nana7miClaimResult()

    /** 400 bad_order_no：这串东西根本不像个单号。 */
    data object BadNumber : Nana7miClaimResult()

    /** 400 order_not_paid：单号是对的，但这笔的钱还没付完。 */
    data object NotPaid : Nana7miClaimResult()

    /**
     * 400 order_not_a_plan：单号是对的，但这笔买的不是 Pro / Max 方案。
     *
     * 爱发电主页上「赞助」入口就贴在方案旁边，买错的人手里那个号是**真的**，
     * 让他去检查有没有抄错只会让他一遍遍重抄同一串数字。
     */
    data object NotAPlan : Nana7miClaimResult()

    /** 429 / 5xx / 网络：不是他的问题，可以再试。 */
    data class Retry(val cause: Exception? = null) : Nana7miClaimResult()
}

suspend fun PixshaftApi.claimAfdianOrder(uid: Long, outTradeNo: String): Nana7miClaimResult {
    if (uid <= 0L) return Nana7miClaimResult.BadNumber
    return try {
        val response = afdianClaim(Nana7miClaimReq(uid, outTradeNo))
        if (response.isSuccessful) {
            return Nana7miClaimResult.Success(response.body()?.plan)
        }
        // 错误体是 JSON `{ error }`；拿不到就只按状态码分。
        val error = runCatching {
            response.errorBody()?.string()?.let { raw ->
                JsonParser.parseString(raw).asJsonObject.get("error")?.asString
            }
        }.getOrNull()
        when (response.code()) {
            // 400 里混着三件完全不同的事，只有第一件是「你手里那个号有问题」。另外两件
            // 他抄的号是对的 —— 一笔还没付完，一笔买的根本不是方案。都翻译成「格式不对」，
            // 人只会对着一串正确的数字反复重抄。
            400 -> when (error) {
                "order_not_paid" -> Nana7miClaimResult.NotPaid
                "order_not_a_plan" -> Nana7miClaimResult.NotAPlan
                else -> Nana7miClaimResult.BadNumber
            }
            // 404 只有带着 `order_not_found` 才是「爱发电不认识这个单号」；别的 404（路由没
            // 挂、边缘代理答的）是服务端的事，让用户「稍后再试」而不是去怀疑自己抄错了。
            404 -> if (error == "order_not_found") Nana7miClaimResult.NotFound else Nana7miClaimResult.Retry()
            409 -> if (error == "grant_refused") Nana7miClaimResult.Refused else Nana7miClaimResult.Taken
            // 剩下的全归「不是他的问题」：429 是每 uid 6 次/分钟的闸，连按几下就到；5xx 和
            // 边缘代理可能冒出来的任何状态码都是我们这边的事。只有 400 才该让他去改输入。
            else -> Nana7miClaimResult.Retry()
        }
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: Exception) {
        Nana7miClaimResult.Retry(e)
    }
}

data class Nana7miInvalidReq(
    val uid: Long,
    val refreshTokenHash: String,
)

data class Nana7miInvalidAck(
    val ok: Boolean = false,
    val uid: Long? = null,
    val disabled: Boolean = false,
)

data class Nana7miSearchTelemetryReq(
    val eventId: String,
    val flowId: String,
    val eventType: String,
    val occurredAt: Long,
    val requesterUid: Long,
    val borrowedUid: Long?,
    val query: String,
    val contentType: String,
    val page: String,
    val route: String,
    val outcome: String,
    val flowOutcome: String?,
    val reason: String?,
    val errorType: String?,
    val httpStatus: Int?,
    val durationMs: Long?,
    val appVersion: String,
    val appChannel: String,
    val borrowSource: String? = null,
    val borrowApp: String? = null,
)

data class Nana7miSearchTelemetryAck(
    val ok: Boolean = false,
    val eventId: String? = null,
    val duplicate: Boolean = false,
)

data class Nana7miSearchTelemetryBatchReq(
    val events: List<Nana7miSearchTelemetryReq>,
)

/**
 * [accepted] events passed server-side validation, of which [stored] were new and
 * [duplicate] had already been recorded; [rejected] were dropped as malformed and
 * will never be accepted, so the client must not resend them.
 */
data class Nana7miSearchTelemetryBatchAck(
    val ok: Boolean = false,
    val accepted: Int = 0,
    val stored: Int = 0,
    val duplicate: Int = 0,
    val rejected: Int = 0,
)

/**
 * [maxAgeMs]：这次调用能容忍多旧的一页；服务端还有一个更硬的上限（默认 24h）。
 * [page]：`first` / `next` —— 命中时服务端按它计费（整次搜索 / 一次翻页），和真借号一样。
 */
data class Nana7miSearchCacheLookupReq(
    val uid: Long,
    val kind: String,
    val key: String,
    val maxAgeMs: Long?,
    val page: String,
    /** 本页的 lookup/bypass、借号和 request 遥测共用的幂等 ID。 */
    val requestId: String? = null,
    val source: String? = null,
    val app: String? = null,
    val keyword: String? = null,
)

/**
 * [page] 是当初存进去的那份搜索响应原文（`{ illusts|novels: [...], next_url }`），
 * 用 Gson 按对应的列表模型解析即可；`hit == false` 时为 null。
 */
data class Nana7miSearchCacheLookupResp(
    val hit: Boolean? = null,
    val page: JsonElement? = null,
    val storedAt: Long? = null,
    val ageMs: Long? = null,
    /** miss 后短时有效的一次性回填凭证；旧服务端不返回时客户端直接跳过回填。 */
    val storeToken: String? = null,
    /** 命中已计费之后的额度（同 /v1/account/nana7mi 返回的 quotas）；额度满了整个响应是 429。 */
    val quotas: List<Nana7miQuotaWindow>? = null,
    val plan: Nana7miPlan? = null,
)

data class Nana7miSearchCacheStoreReq(
    val uid: Long,
    val kind: String,
    val key: String,
    val page: JsonElement,
    val storeToken: String,
)

/** 回填可能返回 200 拒绝。翻页绕过遇到 borrow_unverified 可在成功遥测后重试。 */
data class Nana7miSearchCacheStoreResp(
    val stored: Boolean? = null,
    val reason: String? = null,
)

/**
 * 一只配额桶的当前状态。字段名和服务端 JSON 一致。
 *
 * 两只桶都是**固定桶**（服务端 `NANA7MI_BORROW_WINDOWS`）：到了 [resetsAt] 整份额度归零，
 * 不是滑动窗口的「回一格」。所以文案该写「X 后重置」，不能写「X 后 +1 次」。
 */
data class Nana7miQuotaWindow(
    /** `session`（5 小时）/ `weekly`（7 天）。新桶由服务端加，客户端照 [windowHours] 渲染即可。 */
    val key: String = "",
    /** 借号被这只桶拦下时 429 里的 `scope`，用来把拒绝原因对回具体某一行。 */
    val scope: String = "",
    val windowHours: Int = 0,
    /**
     * 已用「次数」，**是小数**：新搜索算 1 次，往下翻一页算 0.2 次（服务端
     * `NANA7MI_COST_PAGE`）。所以这里不能声明成 Int —— Gson 拿 1.2 去填 Int 会直接抛，
     * 整页变成「加载失败」。
     */
    val used: Double = 0.0,
    val max: Int = 0,
    /** null = 这只桶没启用（服务端设了 0），**不是** 0。0 才是「用完了」。 */
    val remaining: Double? = null,
    /** 整份额度回满的时刻（epoch ms）。null = 当前没有开着的桶，没有可倒计时的东西。 */
    val resetsAt: Long? = null,
)

/**
 * [serverTime] 是服务端此刻的时间。倒计时必须拿它当基准算，不能用设备时钟——两边差几分钟，
 * 「还剩多久重置」就会明显不对，而用户手机的时间我们管不了。
 */
data class Nana7miQuotaResponse(
    val uid: Long? = null,
    val serverTime: Long? = null,
    /** 和 [AppConfigResponse.plan] 同一个东西。这条路由本来就要签名，所以一直给得到。 */
    val plan: Nana7miPlan? = null,
    val quotas: List<Nana7miQuotaWindow> = emptyList(),
)

sealed class Nana7miQuotaResult {
    /** [serverTime] 已经解析好，调用方直接拿它减 [Nana7miQuotaWindow.resetsAt]。 */
    data class Success(
        val quotas: List<Nana7miQuotaWindow>,
        val serverTime: Long,
        /** 服务端此刻认的档位。比冷启动缓存的那份新，用量页优先用它。 */
        val plan: Nana7miPlan? = null,
        /** 只有云翻译额度会带：当前翻译引擎，用量页把它写进分组标题。 */
        val engine: CloudTranslateEngine? = null,
    ) : Nana7miQuotaResult()

    data class HttpFailure(val status: Int) : Nana7miQuotaResult()
    data class NetworkFailure(val cause: java.io.IOException) : Nana7miQuotaResult()
    data class InvalidResponse(val cause: Exception? = null) : Nana7miQuotaResult()

    /** 只有云翻译额度会回这个：服务端明确说功能关着，用量页不该画一组永远用不上的桶。 */
    data object Disabled : Nana7miQuotaResult()
}

/**
 * 安全版用量查询：取消照常向上抛，网络/HTTP/脏响应都变成显式结果值——和 [fetchNana7mi]
 * 一个路子。这是个纯展示接口，任何一种失败都只该让页面显示「加载失败」，不该崩。
 */
suspend fun PixshaftApi.fetchNana7miQuota(uid: Long): Nana7miQuotaResult {
    if (uid <= 0L) return Nana7miQuotaResult.InvalidResponse()
    return try {
        val response = fetchNana7miQuotaRaw(Nana7miRequest(uid))
        if (!response.isSuccessful) return Nana7miQuotaResult.HttpFailure(response.code())
        val body = response.body() ?: return Nana7miQuotaResult.InvalidResponse()
        if (body.quotas.isEmpty()) return Nana7miQuotaResult.InvalidResponse()
        // serverTime 缺失（老服务端）时退回本机时钟：倒计时可能偏一点，但整页还能看，
        // 比因为少一个字段就把页面判成加载失败强。
        Nana7miQuotaResult.Success(
            body.quotas,
            body.serverTime ?: System.currentTimeMillis(),
            body.plan,
        )
    } catch (ce: CancellationException) {
        throw ce
    } catch (io: java.io.IOException) {
        Nana7miQuotaResult.NetworkFailure(io)
    } catch (e: Exception) {
        Nana7miQuotaResult.InvalidResponse(e)
    }
}

// ──────────────────────────── 云翻译 ────────────────────────────

/** 服务端只读 `uid` / `texts` / `lang`，多余字段一律忽略，所以这里也只有这三个。 */
data class TranslateRequest(
    val uid: Long,
    val texts: List<String>,
    /** 服务端白名单：zh-CN / zh-TW / en / ja / ko / ru / tr，即 app 自己的 UI 语言。 */
    val lang: String,
)

data class TranslateResponse(
    val uid: Long? = null,
    /** 与请求 `texts` 等长、同序；服务端已经校验过长度，对不上会直接回 502。 */
    val translations: List<String>? = null,
    val engine: CloudTranslateEngine? = null,
    val serverTime: Long? = null,
    val plan: Nana7miPlan? = null,
    /** 扣完这一笔之后的读数，和 [Nana7miQuotaWindow] 同形，只是单位是字符。 */
    val quotas: List<Nana7miQuotaWindow> = emptyList(),
)

data class TranslateQuotaResponse(
    val uid: Long? = null,
    val serverTime: Long? = null,
    val enabled: Boolean? = null,
    val engine: CloudTranslateEngine? = null,
    val plan: Nana7miPlan? = null,
    val quotas: List<Nana7miQuotaWindow> = emptyList(),
)

sealed class TranslateResult {
    data class Success(
        val translations: List<String>,
        val quotas: List<Nana7miQuotaWindow>,
        val serverTime: Long,
        val plan: Nana7miPlan? = null,
        val engine: CloudTranslateEngine? = null,
    ) : TranslateResult()

    /** 429：既可能是两只额度桶（[Nana7miResult.RateLimited.isQuota]），也可能是每分钟限流。 */
    data class RateLimited(val limit: Nana7miResult.RateLimited) : TranslateResult()

    /** 503 `translate_disabled`：服务端把功能关了。下一次 `/v1/config` 会把开关同步回来。 */
    data object Disabled : TranslateResult()

    /** 其它非 2xx。[error] 是服务端的 snake_case 错误码（`upstream_timeout` 之类），拿来给用户看。 */
    data class HttpFailure(val status: Int, val error: String? = null) : TranslateResult()
    data class NetworkFailure(val cause: java.io.IOException) : TranslateResult()
    data class InvalidResponse(val cause: Exception? = null) : TranslateResult()
}

private data class ErrorBody(val error: String? = null)

/**
 * 安全版云翻译：取消照常上抛，其余失败都变成结果值。[texts] 为空直接回空成功，不打网络。
 */
suspend fun PixshaftApi.translateTexts(uid: Long, texts: List<String>, lang: String): TranslateResult {
    if (uid <= 0L) return TranslateResult.InvalidResponse()
    if (texts.isEmpty()) return TranslateResult.Success(emptyList(), emptyList(), System.currentTimeMillis())
    return try {
        val response = translateRaw(TranslateRequest(uid, texts, lang))
        decodeTranslationResponse(response, texts.size)
    } catch (ce: CancellationException) {
        throw ce
    } catch (io: java.io.IOException) {
        TranslateResult.NetworkFailure(io)
    } catch (e: Exception) {
        TranslateResult.InvalidResponse(e)
    }
}

internal fun decodeTranslationResponse(response: Response<TranslateResponse>, expected: Int): TranslateResult {
    return when {
        response.isSuccessful -> {
            val body = response.body() ?: return TranslateResult.InvalidResponse()
            val translations = body.translations
            if (translations == null || translations.size != expected) {
                return TranslateResult.InvalidResponse()
            }
            // Gson 会把 JSON null 原样塞进 List<String>，下游 isNotEmpty() 就是 NPE。服务端
            // 已把 null 写成 ""，这里再兜一层，别让一个坏元素把整批翻译变成崩溃。
            TranslateResult.Success(
                translations.map { (it as String?) ?: "" },
                body.quotas,
                body.serverTime ?: System.currentTimeMillis(),
                body.plan,
                body.engine,
            )
        }
        response.code() == 429 -> TranslateResult.RateLimited(parseRateLimited(response))
        else -> {
            val error = parseErrorCode(response)
            if (response.code() == 503 && error == "translate_disabled") {
                TranslateResult.Disabled
            } else {
                TranslateResult.HttpFailure(response.code(), error)
            }
        }
    }
}

private fun parseErrorCode(response: Response<*>): String? = try {
    response.errorBody()?.string()?.takeIf { it.isNotBlank() }?.let {
        rateLimitGson.fromJson(it, ErrorBody::class.java)?.error
    }
} catch (ce: CancellationException) {
    throw ce
} catch (e: Exception) {
    null
}

/**
 * 云翻译额度，只读。和 [fetchNana7miQuota] 同一个结果类型，用量页两组桶共用一套渲染；
 * 服务端说 `enabled:false` 时回 [Nana7miQuotaResult.Disabled]，那一组不画。
 */
suspend fun PixshaftApi.fetchTranslateQuota(uid: Long): Nana7miQuotaResult {
    if (uid <= 0L) return Nana7miQuotaResult.InvalidResponse()
    return try {
        val response = fetchTranslateQuotaRaw(Nana7miRequest(uid))
        if (!response.isSuccessful) return Nana7miQuotaResult.HttpFailure(response.code())
        val body = response.body() ?: return Nana7miQuotaResult.InvalidResponse()
        if (body.enabled == false) return Nana7miQuotaResult.Disabled
        if (body.quotas.isEmpty()) return Nana7miQuotaResult.InvalidResponse()
        Nana7miQuotaResult.Success(
            body.quotas,
            body.serverTime ?: System.currentTimeMillis(),
            body.plan,
            body.engine,
        )
    } catch (ce: CancellationException) {
        throw ce
    } catch (io: java.io.IOException) {
        Nana7miQuotaResult.NetworkFailure(io)
    } catch (e: Exception) {
        Nana7miQuotaResult.InvalidResponse(e)
    }
}

sealed class Nana7miCheckoutResult {
    /** [url] 直接丢给浏览器就行，身份已经烤在里面了。 */
    data class Success(val url: String) : Nana7miCheckoutResult()

    /** 服务端还没配好爱发电（503），或者这一档暂时不卖。 */
    data object Unavailable : Nana7miCheckoutResult()
    data class Failure(
        val cause: Exception? = null,
        val httpCode: Int? = null,
    ) : Nana7miCheckoutResult()
}

/**
 * 要一条带身份的下单链接。
 *
 * 失败一律降级成显式结果值：这条路径上任何一种失败都只该让按钮回弹并提示一句，绝不能
 * 把用户从「我正想付钱」的那一刻踢进一个崩溃。
 *
 * **拿不到链接时不要退回去打开爱发电主页**。那种单子回来是没有身份的，只能落到后台
 * 等人工认领 —— 用户付了钱却看不到额度变化，比让他等一会儿再试糟得多。
 */
suspend fun PixshaftApi.requestAfdianCheckout(
    uid: Long,
    plan: String,
    months: Int = 1,
    client: Nana7miCheckoutClient? = null,
): Nana7miCheckoutResult {
    if (uid <= 0L) return Nana7miCheckoutResult.Failure()
    return try {
        val response = afdianCheckout(Nana7miCheckoutReq(uid, plan, months, client))
        if (response.code() == 503) return Nana7miCheckoutResult.Unavailable
        if (!response.isSuccessful) return Nana7miCheckoutResult.Failure(httpCode = response.code())
        val url = response.body()?.url
        if (url.isNullOrBlank()) Nana7miCheckoutResult.Failure()
        else Nana7miCheckoutResult.Success(url)
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: Exception) {
        Nana7miCheckoutResult.Failure(e)
    }
}

data class Nana7miResponse(
    val uid: Long? = null,
    val account: AccountResponse? = null,
    val updatedAt: Long? = null,
    val expiresAt: Long? = null,
    val expired: Boolean? = null,
)

/** Validated data handed to business code; all wire-level nullable fields are resolved. */
data class Nana7miPayload(
    val uid: Long,
    val account: AccountResponse,
    val updatedAt: Long,
    val expiresAt: Long,
    val expired: Boolean,
)

sealed class Nana7miResult {
    data class Success(val value: Nana7miPayload) : Nana7miResult()

    /** The server accepted the borrow request but currently has no account to dispatch. */
    data object NoAccount : Nana7miResult()

    /**
     * The borrowed account is not (or is no longer) a Pixiv premium member, so it cannot serve the
     * premium-only sorts this whole feature exists for. Search must fall back to the preview
     * endpoint, and [account] gets reported online so the server reclassifies the row and stops
     * dispatching it (`saveOnline` pauses dispatch for any report whose `is_premium` is not true).
     */
    data class NotPremium(val uid: Long, val account: AccountResponse) : Nana7miResult()
    /**
     * 服务端拒了这次借号。两种来源，靠 [scope] 区分，客户端必须分得开：
     *  - `uid_5h` / `uid_weekly` —— 配额桶满了，[resetsAt] 是整份额度回满的时刻，最长几小时到几天，
     *    值得告诉用户；
     *  - `global` / `ip` / `uid` —— 每分钟限流器，最多 60 秒，等一下就好，不该打扰用户。
     *
     * 全部可空：老服务端（或限流器那条路径）不带这些字段，缺了就当不知道，不能瞎猜。
     */
    data class RateLimited(
        val retryAfterSeconds: Long?,
        val scope: String? = null,
        val resetsAt: Long? = null,
        val serverTime: Long? = null,
    ) : Nana7miResult() {

        /** 是不是配额桶满（而不是每分钟限流）。只有这种才值得提示用户。 */
        val isQuota: Boolean get() = scope == "uid_5h" || scope == "uid_weekly"
    }
    data class HttpFailure(val status: Int) : Nana7miResult()
    data object InvalidRequest : Nana7miResult()
    data class NetworkFailure(val cause: java.io.IOException) : Nana7miResult()
    data class InvalidResponse(val cause: Exception? = null) : Nana7miResult()
}

/**
 * Safe Nana7mi call for business code. Cancellation still propagates, while
 * network, HTTP and malformed-payload failures become explicit result values.
 */
/** 429 的响应体（服务端 `denyRate` 和配额拒绝共用这个形状，字段各有多寡）。 */
private data class Nana7miRateLimitBody(
    val scope: String? = null,
    val retryAfterSeconds: Long? = null,
    val serverTime: Long? = null,
    val quotas: List<Nana7miQuotaWindow>? = null,
)

private val rateLimitGson by lazy { com.google.gson.Gson() }

/**
 * 429 的细节在 body 里，不在头里：`Retry-After` 只有秒数，说不出是哪一档卡住的，也说不出
 * 什么时候回满。解析失败就退回只读头 —— 提示不出来是小事，把一次搜索搞崩是大事。
 */
private fun parseRateLimited(response: Response<*>): Nana7miResult.RateLimited {
    val headerRetry = response.headers()["Retry-After"]?.toLongOrNull()
    val body = try {
        response.errorBody()?.string()?.takeIf { it.isNotBlank() }?.let {
            rateLimitGson.fromJson(it, Nana7miRateLimitBody::class.java)
        }
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: Exception) {
        null
    } ?: return Nana7miResult.RateLimited(headerRetry)

    // resetsAt 取被点名那一档的 —— 提示要说的是「这一档什么时候回满」，不是随便哪一档。
    val resetsAt = body.quotas?.firstOrNull { it.scope == body.scope }?.resetsAt
    return Nana7miResult.RateLimited(
        retryAfterSeconds = body.retryAfterSeconds ?: headerRetry,
        scope = body.scope,
        resetsAt = resetsAt,
        serverTime = body.serverTime,
    )
}

suspend fun PixshaftApi.fetchNana7mi(
    uid: Long,
    requestId: String? = null,
    source: String? = null,
    app: String? = null,
    includeSourceInBody: Boolean = false,
): Nana7miResult {
    if (uid <= 0L) return Nana7miResult.InvalidRequest
    return try {
        val bodySource = if (includeSourceInBody) source else null
        val bodyApp = if (includeSourceInBody && source != null) app else null
        val response = fetchNana7miRaw(
            body = Nana7miRequest(
                uid = uid,
                requestId = requestId,
                source = bodySource,
                app = bodyApp,
            ),
            borrowSource = source,
            borrowApp = if (source != null) app else null,
        )
        when (response.code()) {
            404 -> Nana7miResult.NoAccount
            429 -> parseRateLimited(response)
            else -> {
                if (!response.isSuccessful) return Nana7miResult.HttpFailure(response.code())
                val body = response.body() ?: return Nana7miResult.InvalidResponse()
                val responseUid = body.uid ?: return Nana7miResult.InvalidResponse()
                val rawAccount = body.account ?: return Nana7miResult.InvalidResponse()
                val rawUser = rawAccount.user
                val updatedAt = body.updatedAt ?: return Nana7miResult.InvalidResponse()
                val expiresAt = body.expiresAt ?: return Nana7miResult.InvalidResponse()
                val expired = body.expired ?: return Nana7miResult.InvalidResponse()
                if (
                    responseUid <= 0L ||
                    (rawUser != null && rawUser.id != responseUid) ||
                    rawAccount.access_token.isNullOrBlank() ||
                    rawAccount.refresh_token.isNullOrBlank() ||
                    updatedAt <= 0L ||
                    expiresAt < updatedAt
                ) {
                    return Nana7miResult.InvalidResponse()
                }
                // 服务端剥离号主个人信息（邮箱、昵称、头像等）后只下发最小 token 与 user:{id,is_premium}；
                // 若未来版本连 user 也省略，则只按 responseUid 构造最小 User(id) 而不臆造任何个人信息。
                val account = if (rawUser == null) {
                    rawAccount.copy(user = User(id = responseUid))
                } else {
                    rawAccount
                }
                // 借号的全部意义就是会员专属 sort，非会员号发出去必然被 pixiv 拒。服务端的派发池
                // 本来就只收 is_premium = 1，所以这里是纵深防御（也能自愈分类错乱的行）。
                // 只认显式的 false：字段缺失(null)当作未知，照旧交给 pixiv 裁决——绝不能凭 null
                // 把一个号踢出池子。
                if (account.user?.is_premium == false) {
                    return Nana7miResult.NotPremium(responseUid, account)
                }
                Nana7miResult.Success(
                    Nana7miPayload(responseUid, account, updatedAt, expiresAt, expired),
                )
            }
        }
    } catch (ce: CancellationException) {
        throw ce
    } catch (io: java.io.IOException) {
        Nana7miResult.NetworkFailure(io)
    } catch (e: Exception) {
        Nana7miResult.InvalidResponse(e)
    }
}

data class RestoreRequestAck(
    val ok: Boolean = false,
    val found: Boolean = false,
)

data class RestoreConfirmReq(
    val email: String,
    val code: String,
)

data class RestoreConfirmResp(
    val uid: Long? = null,
    val account: AccountResponse? = null,
    val updatedAt: Long = 0L,
)

data class UidReq(val uid: Long)

data class BindStatusResp(
    val bound: Boolean = false,
    val emailMasked: String? = null,
    val updatedAt: Long = 0L,
)

data class BindDeleteAck(
    val ok: Boolean = false,
    val deleted: Int = 0,
)
