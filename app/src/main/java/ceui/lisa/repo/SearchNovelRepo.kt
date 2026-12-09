package ceui.lisa.repo

import android.text.TextUtils
import ceui.lisa.BuildConfig
import ceui.lisa.activities.Shaft
import ceui.lisa.core.NovelFilterMapper
import ceui.pixiv.api.Client
import ceui.lisa.model.ListNovel
import ceui.lisa.repo.ViewerBookmarkState.withViewerBookmarkState
import ceui.lisa.viewmodel.SearchModel
import ceui.pixiv.actions.Nana7miSearchTelemetry
import ceui.pixiv.actions.observeFirstOrRun
import ceui.pixiv.actions.trackOrRun
import ceui.pixiv.api.model.AccountResponse
import ceui.pixiv.config.RemoteAppConfig
import ceui.pixiv.db.mirror.BookmarkMirrorService
import ceui.pixiv.nana7mi.host.Nana7miTelemetryFlowHooks
import ceui.pixiv.nana7mi.host.SearchCachePageAdapter
import ceui.pixiv.nana7mi.host.ShaftNana7miSession
import ceui.pixiv.nana7mi.session.BorrowFallbackTarget
import ceui.pixiv.nana7mi.session.BorrowedSession
import ceui.pixiv.nana7mi.session.BorrowedSessionState
import ceui.pixiv.nana7mi.session.PixivSearchRouting
import ceui.pixiv.nana7mi.session.SearchCacheKind
import ceui.pixiv.nana7mi.session.SearchCacheProtocol
import ceui.pixiv.nana7mi.session.SearchRouteDecision
import ceui.pixiv.nana7mi.session.executeFirstPage
import ceui.pixiv.nana7mi.session.executeNextPage
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.search.SortType
import ceui.pixiv.ui.search.v3.DurationBucket
import ceui.pixiv.ui.search.v3.SearchTarget
import ceui.lisa.core.ResponseMapper
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import java.time.LocalDate

class SearchNovelRepo @JvmOverloads constructor(
    var keyword: String?,
    private var sortType: String?,
    var searchType: String?,
    var starSize: String?,
    private var isPremium: Boolean?,
    private var startDate: String?,
    private var endDate: String?,
    private var r18Restriction: Int?,
    private var bookmarkMin: Int? = null,
    private var bookmarkMax: Int? = null,
    private var genre: Int? = null,
    private var lang: String? = null,
    private var searchAiType: Int? = null,
    private var isOriginalOnly: Boolean? = null,
    private var isReplaceableOnly: Boolean? = null,
    // 正文长度 / 阅读用时 6 项 —— V3 sheet 写入；mockup 参数名待真实抓包替换
    private var textLengthMin: Int? = null,
    private var textLengthMax: Int? = null,
    private var wordCountMin: Int? = null,
    private var wordCountMax: Int? = null,
    private var readingTimeMin: Int? = null,
    private var readingTimeMax: Int? = null,
    /**
     * 投稿期间相对预设档（[DurationBucket].name 字串形式）—— V3 sheet 写入。
     * 与 [startDate]/[endDate] 互斥：非 null 时 [initApi] 当场算 today−N 覆盖发出去，
     * 跨午夜也不会窗口停滞。null 时直接用 [startDate]/[endDate]（指定期间自定义）。
     */
    private var durationBucket: String? = null,
    /**
     * 「可能妨碍搜索的作品」（官方 app「其他条件」同名开关）—— app-api
     * `include_potential_violation_works`：null = 不传（服务端默认包含，等价 web `dgw=1`「显示」）；
     * false = 不显示（`dgw=0`）。默认档保持「不传」，URL 与旧版一致，不吃掉既有搜索缓存。
     */
    private var includePotentialViolationWorks: Boolean? = null,
    // 进程级服务，由构造方（Fragment）从 ServicesProvider 取出注入；Repo 自己不认识 Application。
    private val nana7miSessionService: ShaftNana7miSession,
    private val nana7miTelemetryService: Nana7miSearchTelemetry,
    private val remoteAppConfig: RemoteAppConfig,
    private val bookmarkMirror: BookmarkMirrorService,
) {

    /** 下一页游标（`next_url`），由调用方在翻页前写入；对齐旧 RemoteRepo 的同名属性。 */
    var nextUrl: String = ""

    // 小说侧的搜索过滤器（通用屏蔽 tag/ID/用户 + 反刷屏 + 收藏数区间兜底；R-18 / AI 在这里统一放行，
    // 由搜索页打隐藏标记，见 ceui.pixiv.ui.search.shouldHideSearchNovel）。档位在 update() 里推给它（与 SearchIllustRepo 的 FilterMapper 同套路），
    // 所以构造期就建好。enableFilterStarSize：非会员端点会无视 bookmark_num_min/max，
    // 靠它在客户端二次兜底，否则「喜欢！数」筛选会静默消失。
    private val filterMapper: NovelFilterMapper = NovelFilterMapper().enableFilterStarSize()
    @Volatile
    private var nana7miSession: BorrowedSession<AccountResponse> = nana7miSessionService.newSession()
    @Volatile
    private var nana7miTelemetry: Nana7miSearchTelemetry.Flow? = null

    /** 本轮首屏定下的缓存容忍度，翻页沿用——翻页期间跨了午夜也不该让同一轮列表换一套规则。 */
    @Volatile
    private var cacheMaxAgeMs = SearchCacheProtocol.MAX_AGE_FRESH_MS

    fun mapper(): ResponseMapper<ListNovel> = filterMapper

    /** 首屏请求。挂起点全在网络 / 借号里，调用方不必再切 IO。 */
    suspend fun initApi(
        bypassCache: Boolean = false,
        onBorrowedResult: (fromCache: Boolean) -> Unit = {},
    ): ListNovel {
        // A late completion from an older query must not overwrite the account for this query.
        val currentNana7miSession = nana7miSessionService.newSession()
        nana7miSession = currentNana7miSession
        nana7miTelemetry = null
        val useBookmarkQuery = (bookmarkMin ?: 0) > 0 || (bookmarkMax ?: 0) > 0
        val keywordSuffix = if (useBookmarkQuery) "" else when {
            TextUtils.isEmpty(starSize) -> ""
            else -> " $starSize"
        }
        // R18 三档不再拼 -R-18 / R-18 关键字（hack 匹配字面标签会让全年龄/R 混在一起）；
        // 改由搜索页按真实 x_restrict 客户端打隐藏标记（ceui.pixiv.ui.search.shouldHideSearchNovel）。
        val assembledKeyword: String = (keyword + keywordSuffix).trim()

        // 借号路由决策统一交给 pixiv-premium-session 的 PixivSearchRouting：
        // 显式 popular_preview 永远不借号；真会员永远直发；非会员人气排序在远程关停时回退 preview，
        // 仅喜欢数筛选（时间排序）在远程关停或借号失败时回退普通直连保真排序。
        val routeDecision = PixivSearchRouting.decide(
            isPremium = isPremium == true,
            sortType = sortType,
            bookmarkMin = bookmarkMin,
            bookmarkMax = bookmarkMax,
            borrowingEnabled = remoteAppConfig.nana7miSearchEnabled,
        )

        // 投稿期间相对档当场算 today−N(每次 initApi 都重算,跨午夜窗口自动跟随今天);
        // bucket 为空时回落到自定义起止日期
        val (effectiveStartDate, effectiveEndDate) = resolveDateRange()
        val firstMaxAgeMs = SearchCacheProtocol.maxAgeMsFor(
            sortType,
            effectiveStartDate,
            effectiveEndDate,
            LocalDate.now(),
        )
        cacheMaxAgeMs = firstMaxAgeMs

        // 小说端点与插画不同：不传 search_target 时服务端按纯字面 keyword 匹配，
        // 标签同义词/译名不展开（#1038——搜「원신」搜不到 tag「原神」的小说；插画端点
        // 不传≡partial_match_for_tags，不受影响）。所以默认档「标签部分一致」这里
        // **显式**传 partial_match_for_tags（官方 app / PiPixiv 同此），同义词展开回来；
        // 首页 0 结果时再降级成不传重发一次，保住 #906 的纯标题命中（「淫神空间」
        // 「命运的花道」这类关键字只在标题里的作品）。两个档位 curl A/B 实测互斥，
        // 客户端只能这样两段式兼得。
        val explicitSearchTarget = SearchTarget.toQueryValue(searchType)
        val defaultTier = explicitSearchTarget == null
        val effectiveSearchTarget = explicitSearchTarget
            ?: SearchTarget.PartialMatchForTags.apiValue

        // 默认档首页空结果 → 去掉 search_target 按 keyword 语义重发；显式档位不降级
        //（用户点名要严格匹配语义，空了就是空了）。降级页的 next_url 会被 RemoteRepo
        // 存走，翻页自然跟着 keyword 游标走，不会两种语义混页。
        suspend fun withTitleFallback(request: suspend (String?) -> ListNovel): ListNovel {
            val first = request(effectiveSearchTarget)
            if (!defaultTier) return first
            return if (first.novels.isNullOrEmpty()) request(null) else first
        }
        val requesterUid = SessionManager.loggedInUid
        val telemetry = if (BuildConfig.IS_LITE) null else when (routeDecision) {
            is SearchRouteDecision.PopularPreview -> nana7miTelemetryService.beginFlow(
                requesterUid = requesterUid,
                contentType = Nana7miSearchTelemetry.ContentType.NOVEL,
                query = assembledKeyword,
                initialRoute = Nana7miSearchTelemetry.Route.PREVIEW_DIRECT,
                initialReason = routeDecision.reason.wire,
            )
            is SearchRouteDecision.BorrowedOfficial -> nana7miTelemetryService.beginFlow(
                requesterUid = requesterUid,
                contentType = Nana7miSearchTelemetry.ContentType.NOVEL,
                query = assembledKeyword,
                initialRoute = Nana7miSearchTelemetry.Route.BORROWED_OFFICIAL,
            )
            SearchRouteDecision.PlainSearch -> null
        }
        nana7miTelemetry = telemetry

        val api = Client.appApi
        val retryExecutor = nana7miSessionService.retryExecutor

        suspend fun popularPreviewRequest(): ListNovel = retryExecutor.execute(
            stage = "novel_popular_preview",
        ) {
            withTitleFallback { target ->
                api.popularNovelPreview(
                    assembledKeyword,
                    effectiveStartDate,
                    effectiveEndDate,
                    target,
                    bookmarkMin,
                    bookmarkMax,
                    genre,
                    lang,
                    searchAiType,
                    isOriginalOnly,
                    isReplaceableOnly,
                    textLengthMin,
                    textLengthMax,
                    wordCountMin,
                    wordCountMax,
                    readingTimeMin,
                    readingTimeMax,
                    includePotentialViolationWorks,
                )
            }
        }

        suspend fun plainSearchRequest(): ListNovel = retryExecutor.execute(
            stage = "novel_plain_search",
        ) {
            withTitleFallback { target ->
                api.searchNovelLegacy(
                    assembledKeyword,
                    sortType,
                    effectiveStartDate,
                    effectiveEndDate,
                    target,
                    bookmarkMin,
                    bookmarkMax,
                    genre,
                    lang,
                    searchAiType,
                    isOriginalOnly,
                    isReplaceableOnly,
                    textLengthMin,
                    textLengthMax,
                    wordCountMin,
                    wordCountMax,
                    readingTimeMin,
                    readingTimeMax,
                    includePotentialViolationWorks,
                )
            }
        }

        suspend fun fallbackPreview(reason: String): ListNovel {
            Timber.tag(NANA7MI_LOG_TAG).w(
                "stage=route target=novel_popular_preview reason=%s",
                reason,
            )
            return try {
                popularPreviewRequest().also { response ->
                    Timber.tag(NANA7MI_LOG_TAG).d(
                        "stage=novel_popular_preview result=success novel_count=%d has_next=%s",
                        response.novels?.size ?: 0,
                        !response.nextUrl.isNullOrBlank(),
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (error: Throwable) {
                Timber.tag(NANA7MI_LOG_TAG).w(
                    error,
                    "stage=novel_popular_preview result=failure error_type=%s",
                    error.javaClass.simpleName,
                )
                throw error
            }
        }

        // 仅喜欢数筛选（date 排序）的借号失败回退：排序保真走普通官方搜索（sort 此时必为
        // date_desc/date_asc，非会员发也合法），bookmark 参数被服务端忽略后无碍结果正确性。
        suspend fun fallbackPlain(reason: String): ListNovel {
            Timber.tag(NANA7MI_LOG_TAG).w(
                "stage=route target=novel_plain_search reason=%s",
                reason,
            )
            return plainSearchRequest()
        }

        val borrowedRoute = when (routeDecision) {
            is SearchRouteDecision.PopularPreview -> {
                return telemetry.observeFirstOrRun {
                    telemetry.trackOrRun(Nana7miSearchTelemetry.Page.FIRST) { popularPreviewRequest() }
                }
            }
            SearchRouteDecision.PlainSearch -> {
                return telemetry.observeFirstOrRun { plainSearchRequest() }
            }
            is SearchRouteDecision.BorrowedOfficial -> routeDecision
        }

        // 借号之前先问 pixshaft（见 SearchIllustRepo）。key 覆盖 searchNovelWithAuth 的每个参数，
        // 外加「默认档空结果会降级重发」这个语义——它决定了同一组参数最终拿到哪一页。
        val cacheKind = SearchCacheKind.NOVEL
        val cacheKey = SearchCacheProtocol.firstPageKey(
            cacheKind,
            listOf(
                "word" to assembledKeyword,
                "sort" to sortType,
                "start_date" to effectiveStartDate,
                "end_date" to effectiveEndDate,
                "search_target" to effectiveSearchTarget,
                "title_fallback" to defaultTier,
                "bookmark_num_min" to bookmarkMin,
                "bookmark_num_max" to bookmarkMax,
                "genre" to genre,
                "lang" to lang,
                "search_ai_type" to searchAiType,
                // 同 SearchIllustRepo：这个参数也是 searchNovelWithAuth 的入参，必须进 key。
                "include_potential_violation_works" to includePotentialViolationWorks,
                "is_original_only" to isOriginalOnly,
                "is_replaceable_only" to isReplaceableOnly,
                "text_length_min" to textLengthMin,
                "text_length_max" to textLengthMax,
                "word_count_min" to wordCountMin,
                "word_count_max" to wordCountMax,
                "reading_time_min" to readingTimeMin,
                "reading_time_max" to readingTimeMax,
            ),
        )
        Timber.tag(NANA7MI_LOG_TAG).d(
            "stage=novel_flow event=start requester_uid=%d sort=%s keyword_length=%d",
            requesterUid,
            sortType,
            assembledKeyword.length,
        )
        return currentNana7miSession.executeFirstPage {
            this.requesterUid = requesterUid
            idempotencyEnabled = remoteAppConfig.nana7miRequestIdEnabled
            this.bypassCache = bypassCache
            serialStage = "novel_first"
            requestStage = "novel_official_search"
            cache = SearchCachePageAdapter(
                kind = cacheKind,
                key = cacheKey,
                maxAgeMs = firstMaxAgeMs,
                type = ListNovel::class.java,
                stage = "novel_official_search",
                includeSourceInBody = remoteAppConfig.nana7miSourceEnabled,
                keyword = assembledKeyword.takeIf { bypassCache },
            )
            hooks = Nana7miTelemetryFlowHooks.firstPage(
                telemetry = telemetry,
                onBorrowed = { borrowedUid ->
                    Timber.tag(NANA7MI_LOG_TAG).d(
                        "stage=route target=novel_official_search account_uid=%d sort=%s",
                        borrowedUid,
                        sortType,
                    )
                },
                onBorrowedPageResult = onBorrowedResult,
            )
            describeSuccess { response ->
                "novel_count=${response.novels?.size ?: 0} " +
                        "has_next=${!response.nextUrl.isNullOrBlank()}"
            }
            postProcess { it.withViewerBookmarkState(bookmarkMirror) }
            fallback { reason ->
                when (borrowedRoute.fallbackTarget) {
                    BorrowFallbackTarget.POPULAR_PREVIEW -> fallbackPreview(reason.code)
                    BorrowFallbackTarget.PLAIN_SEARCH -> fallbackPlain(reason.code)
                }
            }
            request { account ->
                val authorization = account.authorizationHeader()
                // 降级重发复用同一份 authorization，不再走一次借号/续期。
                withTitleFallback { target ->
                    api.searchNovelWithAuth(
                        authorization,
                        assembledKeyword,
                        sortType,
                        effectiveStartDate,
                        effectiveEndDate,
                        target,
                        bookmarkMin,
                        bookmarkMax,
                        genre,
                        lang,
                        searchAiType,
                        isOriginalOnly,
                        isReplaceableOnly,
                        textLengthMin,
                        textLengthMax,
                        wordCountMin,
                        wordCountMax,
                        readingTimeMin,
                        readingTimeMax,
                        includePotentialViolationWorks,
                    )
                }
            }
        }
    }

    /**
     * 投稿期间 → (start_date, end_date)：
     *   - bucket 非空：今日往前推 N 天/月/年（[DurationBucket.toDateRange]）
     *   - bucket 为空：回落到 [startDate]/[endDate] 原值（V3「指定期间」自定义）
     *   - bucket 名称无效：当作空 bucket 处理（fail-safe）
     */
    private fun resolveDateRange(): Pair<String?, String?> {
        val bucket = durationBucket?.let { name ->
            DurationBucket.values().firstOrNull { it.name == name }
        } ?: return startDate to endDate
        return bucket.toDateRange(LocalDate.now())
    }

    /** 翻页请求，游标取 [nextUrl]。 */
    suspend fun initNextApi(
        bypassCache: Boolean = false,
        onBorrowedResult: (fromCache: Boolean) -> Unit = {},
    ): ListNovel {
        val session = nana7miSession
        val telemetry = nana7miTelemetry
        // Capture the cursor together with the session before this request waits for the
        // process-wide permit; a newer first page may otherwise replace nextUrl.
        val nextPageUrl = nextUrl
        val api = Client.appApi
        val pageCache = when (session.state) {
            is BorrowedSessionState.Active,
            is BorrowedSessionState.CachedCursor,
            -> {
                val cacheKind = SearchCacheKind.NOVEL
                SearchCachePageAdapter(
                    kind = cacheKind,
                    key = SearchCacheProtocol.nextPageKey(cacheKind, nextPageUrl),
                    maxAgeMs = cacheMaxAgeMs,
                    type = ListNovel::class.java,
                    stage = "novel_official_search_next",
                    includeSourceInBody = remoteAppConfig.nana7miSourceEnabled,
                )
            }
            BorrowedSessionState.Idle,
            BorrowedSessionState.Lost,
            -> null
        }
        return session.executeNextPage {
            requesterUid = SessionManager.loggedInUid
            idempotencyEnabled = remoteAppConfig.nana7miRequestIdEnabled
            this.bypassCache = bypassCache
            serialStage = "novel_next"
            requestStage = "novel_official_search_next"
            cache = pageCache
            hooks = Nana7miTelemetryFlowHooks.nextPage(
                telemetry = telemetry,
                onBorrowedPage = pageCache?.takeIf { bypassCache }?.let { it::onBorrowedPage },
                onBorrowedPageResult = onBorrowedResult,
            )
            describeSuccess { response ->
                "novel_count=${response.novels?.size ?: 0} " +
                        "has_next=${!response.nextUrl.isNullOrBlank()}"
            }
            postProcess { it.withViewerBookmarkState(bookmarkMirror) }
            directRequest { api.getNextNovel(nextPageUrl) }
            endPagination { endBorrowedPagination() }
            request { account -> api.getNextNovelWithAuth(account.authorizationHeader(), nextPageUrl) }
        }
    }

    /**
     * 借号在翻页途中失效时的终止页。
     *
     * 这里**绝不能**回落到 [ceui.pixiv.api.API.getNextNovel]：nextUrl 是「会员专属 sort」的
     * 游标，而那个方法没有 explicit-authorization 标记，会被 Client 的拦截器注入当前登录账号的
     * token —— 用非会员的自己的号去打会员游标必然 400，用户每点一次重试就再撞一次，形成死循环。
     *
     * 返回空的终止页（无 next_url）让列表停在已拿到的结果上；重新搜索会走 [initApi] 建新会话、
     * 借一个新号从头开始。
     */
    private fun endBorrowedPagination(): ListNovel {
        // Mapper.apply 会遍历 getList()，null 会 NPE —— 必须显式给空列表。
        return ListNovel().apply { novels = emptyList() }
    }

    fun update(searchModel: SearchModel, keywordSnapshot: String? = searchModel.keyword.value) {
        // 与政策门控共用本代 keyword 快照，避免检查和实际 Retrofit 参数之间产生时序窗口。
        keyword = keywordSnapshot
        // 已下线的「机内自带热度排序」在这里就归一掉（老配置里可能还存着），下游一路
        // 只会看到 pixiv 认识的值——原样发出去是 400 Invalid value，而且 400 不是 OAuth
        // 错误，[isBorrowedAccountUnavailable] 也不成立，会既不回落 preview 又白借一个号。
        // 再过 novelSafe：SearchModel.sortType 与插画共享，插画侧的男/女性向人气（novel
        // 端点不识别）归一到总热度。
        sortType = SortType.novelSafe(SortType.sanitize(searchModel.sortType.value))
        searchType = searchModel.searchType.value
        starSize = searchModel.starSize.value
        // 会员身份在发请求这一刻看 SessionManager（user/detail 的 profile.is_premium 静默同步
        // 维护的那份），不吃搜索页打开时的快照：真会员一律用自己的号打官方 sort，绝不借号；
        // 快照会让「进页后才同步到的会员」白借一次、「进页后才过期的会员」打 400。
        isPremium = SessionManager.isPremium
        startDate = searchModel.startDate.value
        endDate = searchModel.endDate.value
        r18Restriction = searchModel.r18Restriction.value
        bookmarkMin = searchModel.bookmarkMin.value
        bookmarkMax = searchModel.bookmarkMax.value
        genre = searchModel.genre.value
        lang = searchModel.lang.value
        // AI：屏蔽走 search_ai_type=1；「仅看 AI」会话态（issue #909）→ 服务端全返(0)，
        // 再由搜索页客户端打隐藏标记（ceui.pixiv.ui.search.shouldHideSearchNovel）。
        // 「屏蔽 AI」的有效档位优先取搜索页「其他条件」的会话临时值（单击改、不写设置），
        // 没设过才回退全局 isDeleteAIIllust。
        val onlyAi = searchModel.onlyAi.value == true
        val excludeAi = searchModel.sessionExcludeAi.value ?: Shaft.sSettings.isDeleteAIIllust
        // 模糊粒子化或存在豁免作者时服务端不能直接剔除 AI，必须全量返回后由客户端滤/遮。
        val clientSideAi = onlyAi || (excludeAi && Shaft.sSettings.isAiBlockClientSide)
        searchAiType = if (clientSideAi) 0 else if (excludeAi) 1 else 0
        // null 让 retrofit 跳过 query；只有显式 true 才传，行为对齐 iOS（关闭时不带）
        // 「可能妨碍搜索的作品」：只有用户显式关掉才发 false；默认档发 null（不传）。
        includePotentialViolationWorks =
            if (searchModel.includePotentialViolationWorks.value == false) false else null
        isOriginalOnly = if (searchModel.isOriginalOnly.value == true) true else null
        isReplaceableOnly = if (searchModel.isReplaceableOnly.value == true) true else null
        textLengthMin = searchModel.textLengthMin.value
        textLengthMax = searchModel.textLengthMax.value
        wordCountMin = searchModel.wordCountMin.value
        wordCountMax = searchModel.wordCountMax.value
        readingTimeMin = searchModel.readingTimeMin.value
        readingTimeMax = searchModel.readingTimeMax.value
        durationBucket = searchModel.durationBucket.value
        // 搜索页 R-18 与 AI 过滤改由 feeds 侧「只打标记、不丢条目」（支持零请求就地上下屏），
        // 故 filterMapper 统一放行 R-18 与 AI，不在映射期做丢弃式剔除。
        filterMapper.setSearchR18Restriction(0)
        filterMapper.setSkipR18Filter(true)
        filterMapper.setSearchOnlyAi(false)
        filterMapper.setSearchExcludeAi(false)
        filterMapper.setKeepAiForBlur(true)
        // 收藏数区间兜底：非会员端点（popular-preview 预览 / 非会员自己的 token）会静默无视
        // bookmark_num_min/max，这里按 total_bookmarks 在客户端再筛一遍，避免「喜欢！数」静默失效。
        // 不折 starSize 关键字桶——小说路径里官方参数与关键字后缀互斥（见 initApi 的 keywordSuffix），
        // 折进去会覆盖用户显式设的 bookmarkMin，也违背被 WebNovelSearchParamsTest 锁定的策略。
        filterMapper.updateStarSizeLimit(bookmarkMin ?: 0)
        filterMapper.updateStarSizeMaxLimit(bookmarkMax ?: 0)
    }

    private companion object {
        const val NANA7MI_LOG_TAG = "sadadsdasdw2"
    }
}
