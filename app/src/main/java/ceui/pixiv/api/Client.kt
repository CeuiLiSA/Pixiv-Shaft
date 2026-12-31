package ceui.pixiv.api

import ceui.lisa.BuildConfig
import ceui.lisa.activities.Shaft
import ceui.lisa.http.AppApiProxyInterceptor
import ceui.lisa.http.AppApiTimeouts
import ceui.lisa.http.CfPreferredDns
import ceui.lisa.http.CronetInterceptor
import ceui.lisa.http.FirstPartyCronetInterceptor
import ceui.lisa.http.IPv4OnlyDns
import ceui.lisa.http.WebApiTimeouts
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.auth.AuthSessionManager
import ceui.pixiv.auth.DebugAppAuthorization
import ceui.pixiv.auth.MediaAuthSessionManager
import ceui.pixiv.network.FanboxHeaderInterceptor
import ceui.pixiv.network.HeaderInterceptor
import ceui.pixiv.network.OwnSearchLoadInterceptor
import ceui.pixiv.network.RequestLogInterceptor
import ceui.pixiv.network.TokenFetcherInterceptor
import ceui.pixiv.network.WebHeaderInterceptor
import ceui.pixiv.safe.auth.AuthRoutes
import ceui.pixiv.safe.auth.BearerInterceptor
import ceui.pixiv.safe.auth.SessionProvider
import ceui.pixiv.safe.auth.TokenAuthenticator
import ceui.pixiv.services.ServicesProvider
import ceui.pixiv.services.appServices
import ceui.pixiv.session.SessionManager
import ceui.pixiv.shaftapi.ClientVersionInterceptor
import ceui.pixiv.shaftapi.MediaApi
import ceui.pixiv.shaftapi.MediaHttpTransport
import ceui.pixiv.shaftapi.PixshaftApi
import ceui.pixiv.shaftapi.RankTicketInterceptor
import ceui.pixiv.shaftapi.ShaftHmac
import ceui.pixiv.shaftapi.TranslateUserAgentInterceptor
import ceui.pixiv.shaftapi.WorkHarvestConverterFactory
import ceui.pixiv.shaftapi.WorkHarvestResponseObserver
import ceui.pixiv.shaftapi.WorkHarvester
import ceui.pixiv.ui.history.HistoryV2Api
import ceui.pixiv.ui.usage.MembershipTier
import ceui.pixiv.ui.usage.effectiveOwnedTier
import com.google.gson.Gson
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okio.Buffer
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import timber.log.Timber

object Client {

    private val clientManager = ClientManager()

    @Volatile private var _appApi: API? = null

    val appApi: API
        get() {
            return _appApi
                ?: synchronized(this) {
                    _appApi
                        ?: clientManager.createAPPAPI(API::class.java).also {
                            _appApi = it
                        }
                }
        }

    @Synchronized
    fun reset() {
        _appApi = clientManager.createAPPAPI(API::class.java)
        // 网页 API 也带直连拦截器,直连开关切换后必须一起重建,否则要重启 App 才生效。
        _webApi = null
        // comic 同理:它也 applyDirectConnect,漏了这行切完直连开关漫画页还是走旧客户端。
        _comicApi = null
        _fanboxApi = null
        _pivisionHttpClient = null
    }

    @Volatile private var _pivisionHttpClient: OkHttpClient? = null

    val pivisionHttpClient: OkHttpClient
        get() {
            val cached = _pivisionHttpClient
            return if (cached != null) {
                cached
            } else {
                synchronized(this) {
                    _pivisionHttpClient ?: clientManager.createPivisionHttpClient().also {
                        _pivisionHttpClient = it
                    }
                }
            }
        }

    @Volatile private var _fanboxApi: FanboxApi? = null

    val fanboxApi: FanboxApi
        get() {
            val cached = _fanboxApi
            return if (cached != null) {
                cached
            } else {
                val impl = clientManager.createFanboxService(FanboxApi::class.java)
                _fanboxApi = impl
                impl
            }
        }

    @Volatile private var _comicApi: ComicApi? = null

    val comicApi: ComicApi
        get() {
            val cached = _comicApi
            return if (cached != null) {
                cached
            } else {
                val impl = clientManager.createComicService(ComicApi::class.java)
                _comicApi = impl
                impl
            }
        }

    // @Volatile:reset() 可能在设置页线程写,而读者散在各个 UI/IO 协程里 —— 没它切完直连开关
    // 有的线程还会拿到旧客户端。
    @Volatile private var _webApi: PixivWebApi? = null

    val webApi: PixivWebApi
        get() {
            val cached = _webApi
            return if (cached != null) {
                cached
            } else {
                val impl = clientManager.createWebAPIService(PixivWebApi::class.java)
                _webApi = impl
                impl
            }
        }

    val moonAPI: MoonAPI by lazy {
        clientManager.createMoonAPIService(MoonAPI::class.java)
    }

    // pixshaft-api (browse history).
    val pixshaft: PixshaftApi by lazy {
        clientManager.createPixshaftService(PixshaftApi::class.java)
    }

    internal val historyV2: HistoryV2Api by lazy {
        clientManager.createPixshaftService(HistoryV2Api::class.java)
    }

    val cloudSync: ceui.pixiv.sync.CloudSyncApi by lazy {
        clientManager.createPixshaftService(ceui.pixiv.sync.CloudSyncApi::class.java)
    }

    val qrLogin: ceui.pixiv.qrlogin.QrLoginApi by lazy {
        clientManager.createPixshaftService(ceui.pixiv.qrlogin.QrLoginApi::class.java)
    }

    val artlists: ceui.pixiv.ui.artlist.ArtlistApi by lazy {
        clientManager.createPixshaftService(ceui.pixiv.ui.artlist.ArtlistApi::class.java)
    }

    val folders: ceui.pixiv.db.folder.UserFolderApi by lazy {
        clientManager.createPixshaftService(ceui.pixiv.db.folder.UserFolderApi::class.java)
    }

    val community: ceui.pixiv.community.CommunityApi by lazy {
        clientManager.createPixshaftService(ceui.pixiv.community.CommunityApi::class.java)
    }

    /**
     * Media metadata and short-lived COS upload/download authorisation. Object bytes do not pass
     * through the Tokyo API.
     */
    val plazaAPI: ceui.pixiv.plaza.PlazaApi by lazy {
        clientManager.createMediaService(ceui.pixiv.plaza.PlazaApi::class.java)
    }

    val communityPlaza: ceui.pixiv.community.CommunityPlazaApi by lazy {
        clientManager.createMediaService(ceui.pixiv.community.CommunityPlazaApi::class.java)
    }

    val mediaAPI: MediaApi by lazy {
        clientManager.createMediaService(MediaApi::class.java)
    }

    /** 付费榜单票据拦截器：统一经已登记的 legacy bridge 懒解析进程级 [ceui.pixiv.shaftapi.RankTicketProvider]。 */
    internal fun createRankTicketInterceptor(): RankTicketInterceptor =
        RankTicketInterceptor.create(
            ticketSource = { Shaft.getContext().appServices().rankTicketProvider },
            onEvent = { event ->
                runCatching {
                    val services = Shaft.getContext().appServices()
                    val tier = if (BuildConfig.IS_LITE) {
                        MembershipTier.FREE
                    } else {
                        services.remoteAppConfig.nana7miPlan.effectiveOwnedTier()
                    }
                    services.analytics.rankGateServerEvent(
                        route = event.route,
                        requiredTier = event.requiredTier,
                        currentTier = Analytics.userTierOf(tier, SessionManager.isLoggedIn),
                        result = event.result,
                        hadTicket = event.hadTicket,
                    )
                }
            },
        )

    /** 作品与用户元数据采集被动观察桥：统一经已登记的 legacy bridge 解析进程级 [WorkHarvester]。 */
    internal fun observeWorkHarvest(decoded: Any) {
        val harvester = workHarvesterOrNull() ?: return
        runCatching {
            WorkHarvestResponseObserver.dispatch(
                decoded = decoded,
                onIllusts = harvester::observeIllusts,
                onNovels = harvester::observeNovels,
                onUsers = harvester::observeUsers,
                onUserDetail = harvester::observeUserDetail,
            )
        }.onFailure { Timber.tag(WorkHarvester.TAG).w(it, "response observe dispatch failed") }
    }

    internal fun workHarvesterOrNull(): WorkHarvester? =
        runCatching {
            (Shaft.getContext()?.applicationContext as? ServicesProvider)?.workHarvester
        }.getOrNull()
}

class ClientManager {

    companion object {
        const val APP_API_HOST = "https://app-api.pixiv.net"
        const val WEB_API_HOST = "https://www.pixiv.net"
        const val NETEASY_API_HOST = "http://192.243.123.124:3000"

        // pixshaft-api: browse-history backend, real public domain.
        const val PIXSHAFT_API_HOST = "https://pixshaft.com/"
        const val MEDIA_API_HOST = "https://api.pixshaft.com/"
        const val MOON_API_HOST = "${PIXSHAFT_API_HOST}moon/"

        // 服务端 TRANSLATE_UPSTREAM_TIMEOUT_MS 默认 90s，这里比它多留 30s，让「上游超时」
        // 以服务端的 504 到达，而不是客户端先断线变成一句含糊的 timeout。
        const val PIXSHAFT_TRANSLATE_READ_TIMEOUT_SECONDS = 120

        // 插画投稿（/v2/upload/illust）可能携带多张高分辨率原图，不能被默认 10s 读写超时截断。
        const val UPLOAD_ILLUST_WRITE_TIMEOUT_SECONDS = 180
        const val UPLOAD_ILLUST_READ_TIMEOUT_SECONDS = 90

        // pixiv COMIC。和 app-api 同一套 OAuth token,只是换个 host。
        const val COMIC_API_HOST = "https://comic.pixiv.net/"

        // pixiv FANBOX。cookie 认证,和 OAuth 那套无关,见 FanboxHeaderInterceptor。
        const val FANBOX_API_HOST = "https://api.fanbox.cc/"

        /**
         * 所有 Web API 请求和 WebView 统一使用的 User-Agent。 cf_clearance cookie 绑定 UA，WebView 和 OkHttp 必须一致。
         */
        const val WEB_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 6) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.6778.39 Mobile Safari/537.36"

        const val TOKEN_HEAD = "Bearer "

        const val HEADER_AUTH = "authorization"

        // 非 app-api / 非网页 ajax 的客户端（comic / fanbox / moon）仍用这个值；
        // app-api 与 www 网页 ajax 已分别收敛到 AppApiTimeouts / WebApiTimeouts。
        const val REQUIEST_TIME = 10L
    }

    /**
     * App API 代理（PxveAPI 风格），只给 [createAPPAPI] 用 —— 其余 client （web / pixshaft / comic / fanbox /
     * moon）根本不发 app-api/oauth 请求， 挂上去只是一个恒放行的空拦截器。
     *
     * 必须在 [applyDirectConnect] **之前**调用：改写后的域名（用户自建代理）不在 Cronet 的精确 host allowlist 内，直连拦截器会放行给
     * OkHttp 的系统 DNS/TLS， 二者共存互不干扰。
     */
    private fun applyAppApiProxy(builder: OkHttpClient.Builder) {
        if (Shaft.sSettings.isUseAppApiProxy) {
            builder.addInterceptor(AppApiProxyInterceptor())
        }
    }

    private fun applyDirectConnect(builder: OkHttpClient.Builder) {
        if (Shaft.sSettings.isDirectConnect) {
            CronetInterceptor.installOn(builder, Shaft.getContext())
        }
    }

    fun <T> createAPPAPI(service: Class<T>): T {
        // app-api 超时收敛到 AppApiTimeouts；
        // PxveAPI 代理开启时，AppApiProxyInterceptor 改写后的请求仍走本 client，同样生效。
        val okhttpClientBuilder =
            OkHttpClient.Builder()
                .connectTimeout(AppApiTimeouts.CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .writeTimeout(AppApiTimeouts.WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(AppApiTimeouts.READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .dns(IPv4OnlyDns)
                .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))

        RequestLogInterceptor.installOn(okhttpClientBuilder, "Net/AppApi")
        (Shaft.getContext() as? Shaft)?.trackApiActivity(okhttpClientBuilder)
        okhttpClientBuilder.addInterceptor(HeaderInterceptor())
        // Between Header and TokenFetcher on purpose: the borrowed-account marker is only still on
        // the request here (see OwnSearchLoadInterceptor). Lite still contributes Premium accounts
        // via /v1/account/online (only the borrowing flow is hidden), so owner search load must be
        // counted here as well.
        okhttpClientBuilder.addInterceptor(
            OwnSearchLoadInterceptor(
                ownerUid = { SessionManager.loggedInUid },
                isPremium = { SessionManager.isPremium },
                report = { uid, contentType, page, httpStatus ->
                    Shaft.getContext().appServices().nana7miSearchTelemetry
                        .reportOwnRequest(uid, contentType, page, httpStatus)
                },
            ),
        )
        okhttpClientBuilder.addInterceptor(TokenFetcherInterceptor())
        okhttpClientBuilder.addInterceptor { chain ->
            val request = chain.request()
            if (request.url.encodedPath == "/v2/upload/illust") {
                chain
                    .withWriteTimeout(UPLOAD_ILLUST_WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .withReadTimeout(UPLOAD_ILLUST_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .proceed(request)
            } else {
                chain.proceed(request)
            }
        }
        applyAppApiProxy(okhttpClientBuilder)
        applyDirectConnect(okhttpClientBuilder)

        val converterFactory = WorkHarvestConverterFactory(
            delegate = sharedGsonConverterFactory(),
            onIllusts = { items ->
                runCatching { Client.workHarvesterOrNull()?.observeIllusts(items) }
            },
            onNovels = { items ->
                runCatching { Client.workHarvesterOrNull()?.observeNovels(items) }
            },
            onUsers = { items ->
                runCatching { Client.workHarvesterOrNull()?.observeUsers(items) }
            },
            onUserDetail = { detail ->
                runCatching { Client.workHarvesterOrNull()?.observeUserDetail(detail) }
            },
        )
        return Retrofit.Builder()
            .baseUrl(APP_API_HOST)
            .addConverterFactory(converterFactory)
            .client(okhttpClientBuilder.build())
            .build()
            .create(service)
    }

    fun <T> createWebAPIService(service: Class<T>): T {
        // www.pixiv.net 网页 ajax 用独立 WebApiTimeouts，不跟 app-api 混用；
        // 直连（Cronet）路径不改动，仍由 CronetInterceptor 自己处理。
        val httpBuilder =
            OkHttpClient.Builder()
                .connectTimeout(WebApiTimeouts.CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .writeTimeout(WebApiTimeouts.WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(WebApiTimeouts.READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .dns(IPv4OnlyDns)
                .protocols(listOf(Protocol.HTTP_1_1))

        RequestLogInterceptor.installOn(httpBuilder, "Net/WebApi")
        httpBuilder.addInterceptor(WebHeaderInterceptor())
        // issue #959: www.pixiv.net 也走直连(Cronet QUIC + CF IP),否则网页端专属功能
        // (黑名单、Web 首页、按 tag 筛作品…)在没梯子的网络上一律超时。
        applyDirectConnect(httpBuilder)

        return Retrofit.Builder()
            .baseUrl(WEB_API_HOST)
            .addConverterFactory(sharedGsonConverterFactory())
            .client(httpBuilder.build())
            .build()
            .create(service)
    }

    /** 复用进程级共享 Gson，避免为每个 Retrofit 实例冷建独立 TypeAdapter 缓存。 */
    private fun sharedGsonConverterFactory(): GsonConverterFactory =
        GsonConverterFactory.create(Shaft.sGson ?: Gson())

    // pixshaft.com 的 7 个业务接口复用同一份 Retrofit / OkHttpClient（共享 HTTP/2 连接池与 Dispatcher），
    // api.pixshaft.com 的 3 个媒体接口复用另一份，避免 10 个独立客户端各自建连与维护线程池。
    private val pixshaftRetrofit: Retrofit by lazy {
        buildFirstPartyRetrofit(PIXSHAFT_API_HOST, AuthSessionManager)
    }

    private val mediaRetrofit: Retrofit by lazy {
        buildFirstPartyRetrofit(MEDIA_API_HOST, MediaAuthSessionManager)
    }

    fun <T> createPixshaftService(service: Class<T>): T =
        pixshaftRetrofit.create(service)

    fun <T> createMediaService(service: Class<T>): T =
        mediaRetrofit.create(service)

    private fun buildFirstPartyRetrofit(
        baseUrl: String,
        sessions: SessionProvider,
    ): Retrofit {
        val expectedOrigin = baseUrl.toHttpUrl()
        val firstPartyAuthenticator =
            TokenAuthenticator(sessions) { req ->
                AuthRoutes.requiresSession(req) && FirstPartyCronetInterceptor.isSameOrigin(req.url, expectedOrigin)
            }
        val httpBuilder =
            (
                if (baseUrl == MEDIA_API_HOST) {
                    MediaHttpTransport.apiClient.newBuilder().apply {
                        interceptors().removeAll { it is FirstPartyCronetInterceptor }
                    }
                } else {
                    OkHttpClient.Builder().addInterceptor(ClientVersionInterceptor())
                }
                )
                // Fail fast when the history backend is down/overloaded so the UI can
                // fall back to the local DB quickly instead of hanging ~10s.
                .dns(CfPreferredDns)
                .connectTimeout(6, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .readTimeout(8, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .followRedirects(!BuildConfig.DEBUG)
                .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
                // 付费榜单票据（X-Shaft-Entitlement）只属于 pixshaft.com 的榜单路由，媒体 client 不挂。
                .apply { if (baseUrl == PIXSHAFT_API_HOST) addInterceptor(Client.createRankTicketInterceptor()) }
                // PixShaft Auth V2 is independent from Pixiv OAuth. The application
                // interceptor attaches/bootstraps our short access token; OkHttp's
                // Authenticator performs one single-flight refresh after an
                // authoritative 401 and returns one replay request.
                .addInterceptor(
                    BearerInterceptor(sessions) { request ->
                        val url = request.url
                        AuthRoutes.requiresSession(request) ||
                            (
                                baseUrl == PIXSHAFT_API_HOST && url.isHttps && url.host == "pixshaft.com" &&
                                    url.port == 443 && DebugAppAuthorization.forUid(
                                        ceui.pixiv.session.SessionManager.loggedInUid
                                    ) != null && url.encodedPath == "/v1/config"
                                )
                    }
                )
                .authenticator(firstPartyAuthenticator)
                .addInterceptor(TranslateUserAgentInterceptor())
                // X-Shaft-Sign = HMAC-SHA256(被签消息, native SHAFT_EVENTS_HMAC)。签名规则集中在这里，
                // 而不是散到各个 Retrofit 接口上：接口只声明「调什么」，不该顺带背着密码学。
                //
                //  - /v1/account/*：签**请求体**（邮箱备份/恢复、借号、遥测都在这条线上）
                //  - /v1/push/ack ：同上签请求体。应用内推送的已读回执 —— 不签的话任何人都能
                //    替别人「已读」，把一条推送从订户眼前抹掉。
                //  - /v1/config   ：GET 没有 body，服务端拿 **uid 本身**当被签消息。这条路由
                //    是公开的，签名只决定要不要附带订阅档位（档位是「谁在付钱」，不能让任何人
                //    拿一个公开 uid 就查到）。不签照样能用，只是拿不到 plan —— 未登录的冷启动
                //    正是这种情况。
                //
                // Auth V2 灰度期仍发旧 HMAC，让新 APK 可以先于后端上线；服务端有 Bearer 时
                // 优先校验 Bearer，并要求 body.uid 与 token uid 一致。浏览历史仍不签。
                // 空密钥（fork 构建）→ 不加旧头，但 Auth V2 仍可独立工作。
                .addInterceptor { chain ->
                    val req = chain.request()
                    val path = req.url.encodedPath
                    if (baseUrl == PIXSHAFT_API_HOST && req.url.isHttps && req.url.host == "pixshaft.com" &&
                        req.url.port == 443 && path.startsWith("/v1/account/restore/")
                    ) {
                        val grant = DebugAppAuthorization.active()
                        if (grant != null) {
                            return@addInterceptor chain.proceed(
                                req.newBuilder().header("X-Shaft-App-Authorization", grant.credential).build()
                            )
                        }
                    }
                    val message =
                        when {
                            !ShaftHmac.isConfigured -> null
                            path.contains("/v1/account/") ||
                                path.endsWith("/v1/push/ack") ||
                                path == "/v1/works/harvest/probe" ||
                                path == "/v2/auth/qr/create" ||
                                path == "/v2/auth/qr/poll" ||
                                path == "/v2/auth/qr/cancel" ->
                                req.body?.let { body ->
                                    Buffer().also { body.writeTo(it) }.readUtf8()
                                }
                            path.endsWith("/v1/config") -> req.url.queryParameter("uid")
                            else -> null
                        }
                    if (message == null) {
                        chain.proceed(req)
                    } else {
                        val sig = ShaftHmac.signHex(message)
                        chain.proceed(req.newBuilder().header("X-Shaft-Sign", sig).build())
                    }
                }
                .addInterceptor { chain ->
                    val request = chain.request()
                    val path = request.url.encodedPath
                    when {
                        path.endsWith("/v1/account/translate") ->
                            chain.withReadTimeout(PIXSHAFT_TRANSLATE_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS).proceed(request)
                        // The server gives recap sources up to 15s (with cache/SWR + detached cold warm-up).
                        path == "/v1/year-in-review" ->
                            chain.withReadTimeout(20, TimeUnit.SECONDS).proceed(request)
                        else -> chain.proceed(request)
                    }
                }
        // Route pixshaft.com / api.pixshaft.com through the dedicated lightweight first-party
        // CronetEngine (H2 + H1.1, X25519MLKEM768) regardless of Pixiv's direct-connect toggle,
        // while preserving OkHttp's timeouts, followRedirects, and retryOnConnectionFailure 1:1.
        FirstPartyCronetInterceptor.installOn(
            httpBuilder,
            followRedirects = !BuildConfig.DEBUG,
            retryOnConnectionFailure = true,
            authenticator = firstPartyAuthenticator,
        )
        return Retrofit.Builder()
            .baseUrl(baseUrl)
            .addConverterFactory(sharedGsonConverterFactory())
            .client(httpBuilder.build())
            .build()
    }

    /**
     * pixiv COMIC。除了 baseUrl 之外和 [createAPPAPI] 完全一致 —— 同一套 Bearer、同一套 401/token 刷新逻辑,所以
     * [HeaderInterceptor] / [TokenFetcherInterceptor] 直接复用。 comic.pixiv.net 和 app-api
     * 一样在墙内不可达,必须跟着走直连。
     */
    fun <T> createComicService(service: Class<T>): T {
        // comic.pixiv.net 也没有 IPv6 DNS 记录，同样用 IPv4OnlyDns 滤掉污染的 IPv6。
        val httpBuilder =
            OkHttpClient.Builder()
                .connectTimeout(REQUIEST_TIME, TimeUnit.SECONDS)
                .writeTimeout(REQUIEST_TIME, TimeUnit.SECONDS)
                .readTimeout(REQUIEST_TIME, TimeUnit.SECONDS)
                .dns(IPv4OnlyDns)
                .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))

        RequestLogInterceptor.installOn(httpBuilder, "Net/Comic")
        httpBuilder.addInterceptor(HeaderInterceptor())
        httpBuilder.addInterceptor(TokenFetcherInterceptor())
        applyDirectConnect(httpBuilder)

        return Retrofit.Builder()
            .baseUrl(COMIC_API_HOST)
            .addConverterFactory(sharedGsonConverterFactory())
            .client(httpBuilder.build())
            .build()
            .create(service)
    }

    /**
     * pixiv FANBOX。不挂 [HeaderInterceptor](那套 Bearer 在 FANBOX 无效),只挂 [FanboxHeaderInterceptor] 带
     * Origin + WebView cookie。api.fanbox.cc 在墙内不可达, 跟着走直连。
     */
    fun <T> createFanboxService(service: Class<T>): T {
        val httpBuilder =
            OkHttpClient.Builder()
                .connectTimeout(REQUIEST_TIME, TimeUnit.SECONDS)
                .writeTimeout(REQUIEST_TIME, TimeUnit.SECONDS)
                .readTimeout(REQUIEST_TIME, TimeUnit.SECONDS)
                .dns(IPv4OnlyDns)
                .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))

        RequestLogInterceptor.installOn(httpBuilder, "Net/Fanbox")
        httpBuilder.addInterceptor(FanboxHeaderInterceptor())
        applyDirectConnect(httpBuilder)

        return Retrofit.Builder()
            .baseUrl(FANBOX_API_HOST)
            .addConverterFactory(sharedGsonConverterFactory())
            .client(httpBuilder.build())
            .build()
            .create(service)
    }

    /**
     * Pixivision 原生文章抓取客户端：不带登录 Cookie，挂 [CronetInterceptor] 复用直连 H3/ECH
     * 与优选 Cloudflare 边缘 IP，彻底绕开系统 WebView 直连慢/阻断问题。
     */
    fun createPivisionHttpClient(): OkHttpClient {
        val httpBuilder =
            OkHttpClient.Builder()
                .connectTimeout(WebApiTimeouts.CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .writeTimeout(WebApiTimeouts.WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(WebApiTimeouts.READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .dns(IPv4OnlyDns)
                .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))

        RequestLogInterceptor.installOn(httpBuilder, "Net/Pixivision")
        applyDirectConnect(httpBuilder)
        return httpBuilder.build()
    }

    fun <T> createMoonAPIService(service: Class<T>): T {
        val httpBuilder =
            OkHttpClient.Builder()
                .dns(CfPreferredDns)
                .connectTimeout(REQUIEST_TIME, TimeUnit.SECONDS)
                .writeTimeout(REQUIEST_TIME, TimeUnit.SECONDS)
                .readTimeout(REQUIEST_TIME, TimeUnit.SECONDS)
                .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
                .followRedirects(false)
                .addInterceptor(BearerInterceptor(AuthSessionManager))
                .authenticator(
                    TokenAuthenticator(AuthSessionManager) { req ->
                        AuthRoutes.requiresSession(req) &&
                            FirstPartyCronetInterceptor.isSameOrigin(req.url, MOON_API_HOST.toHttpUrl())
                    }
                )
        FirstPartyCronetInterceptor.installOn(
            httpBuilder,
            followRedirects = false,
            retryOnConnectionFailure = true,
            authenticator = TokenAuthenticator(AuthSessionManager) { req ->
                AuthRoutes.requiresSession(req) &&
                    FirstPartyCronetInterceptor.isSameOrigin(req.url, MOON_API_HOST.toHttpUrl())
            },
        )
        return Retrofit.Builder()
            .baseUrl(MOON_API_HOST)
            .addConverterFactory(sharedGsonConverterFactory())
            .client(httpBuilder.build())
            .build()
            .create(service)
    }
}
