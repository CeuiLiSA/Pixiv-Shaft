package ceui.pixiv.actions

import android.content.Context
import ceui.lisa.R
import ceui.pixiv.api.model.Illust
import ceui.loxia.Novel
import ceui.lisa.utils.Common
import ceui.pixiv.api.Client
import ceui.pixiv.cache.ObjectPool
import ceui.loxia.User
import ceui.pixiv.actionqueue.ActionEvent
import ceui.pixiv.actionqueue.ActionQueue
import ceui.pixiv.actionqueue.ActionRequest
import ceui.pixiv.actionqueue.PendingAction
import ceui.pixiv.actionqueue.QueuePolicy
import ceui.pixiv.actionqueue.QueueState
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.analytics.AnalyticsClassifiers
import ceui.pixiv.db.mirror.MirrorContentType
import ceui.pixiv.db.mirror.MirrorRestrict
import ceui.pixiv.events.EventReporter
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.referral.ReferralActivityReporter
import ceui.pixiv.snapshot.AutoSnapshotEngine
import ceui.pixiv.snapshot.SnapshotBackfill
import ceui.pixiv.websocket.AppNetworkMonitor
import ceui.pixiv.websocket.NetworkMonitor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import ceui.pixiv.db.discovery.ProfileManager
import ceui.pixiv.db.mirror.BookmarkMirrorService

/**
 * 收藏 / 关注这类写操作的进程级队列宿主。
 *
 * 队列本体 [ActionQueue] 是可注入的普通对象（为了能单测）；这里负责它在 app 里的
 * 装配、启动时机和失败反馈，是唯一持有实例的地方。UI 不直接碰它，走 [PixivActions]。
 *
 * 一个进程只有一份，由 Hilt 以 @Singleton 构造并经
 * [ceui.pixiv.services.ServicesProvider.pixivActionQueue] 暴露；构造廉价（不建队列、不起协程），
 * 真正的装配在 [start]。
 *
 * 小说的逐篇下载也由这里托管，但进**另一条**队列（独立库，见 [downloadQueue]）：两者共用
 * 同一套登录 / 联网闸门与按账号分账，而下载一批就是几百条，排进收藏那条队列的话，
 * 期间点的收藏要在它们后面等上好几分钟才真正发出去。
 */
@Singleton
class PixivActionQueue private constructor(
    app: Context,
    private val profileManager: ProfileManager,
    private val eventReporter: EventReporter,
    private val bookmarkMirror: BookmarkMirrorService,
    private val analytics: Analytics,
    private val referralActivityReporter: ReferralActivityReporter?,
    @Suppress("UNUSED_PARAMETER") internalMarker: Unit,
) {

    @Inject
    constructor(
        @ApplicationContext app: Context,
        profileManager: ProfileManager,
        eventReporter: EventReporter,
        bookmarkMirror: BookmarkMirrorService,
        analytics: Analytics,
        referralActivityReporter: ReferralActivityReporter,
    ) : this(
        app = app,
        profileManager = profileManager,
        eventReporter = eventReporter,
        bookmarkMirror = bookmarkMirror,
        analytics = analytics,
        referralActivityReporter = referralActivityReporter,
        internalMarker = Unit,
    )

    internal constructor(
        app: Context,
        profileManager: ProfileManager,
        eventReporter: EventReporter,
        bookmarkMirror: BookmarkMirrorService,
        analytics: Analytics,
    ) : this(
        app = app,
        profileManager = profileManager,
        eventReporter = eventReporter,
        bookmarkMirror = bookmarkMirror,
        analytics = analytics,
        referralActivityReporter = null,
        internalMarker = Unit,
    )

    private val app: Context = app.applicationContext

    private val started = AtomicBoolean(false)

    /**
     * 反馈协程的 scope。
     *
     * 必须自带 [CoroutineExceptionHandler]：这里跑的是回滚和 toast，任何一次
     * gson 解析或 ObjectPool 写入抛异常，都会顺着没有 handler 的 SupervisorJob
     * 冒到默认处理器上崩掉整个进程。
     */
    private val feedbackScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, t -> Timber.tag(TAG).e(t, "feedback scope crashed") }
    )

    @Volatile
    private var queue: ActionQueue? = null

    /**
     * 小说下载队列。挂在进程级 scope 上而不是页面上：批量下载点完就退页，下载照跑；
     * 进程被杀后下次启动接着下没下完的。
     */
    @Volatile
    private var downloadQueue: ActionQueue? = null

    /** 「补齐收藏快照」（#1275）：又一条独立队列，业务状态较多，单独成类，同样在 [start] 里启动。 */
    val snapshotBackfill = SnapshotBackfill(this.app)

    private val _queueState = MutableStateFlow<QueueState>(QueueState.Idle)

    /** 主写操作队列（收藏 / 关注）的实时运行态，供本地库清理横幅展示剩余数与限流冷却态。 */
    val queueState: StateFlow<QueueState> = _queueState.asStateFlow()

    /** 幂等。由 [ceui.lisa.activities.Shaft] 调，必须排在 SessionManager.initialize 之后（gate 要读登录态）。 */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        // 进程级共用那一个 monitor：它按订阅数注册/注销系统 NetworkCallback，各自 new 一个
        // 等于各注册一个回调，与该类「全进程只注册一个」的设计相悖。
        val monitor = AppNetworkMonitor.get(app)
        val isOnline = { monitor.isConnected }

        val gate: suspend () -> Boolean = { SessionManager.isLoggedIn && monitor.isConnected }
        val owner: suspend () -> String = { SessionManager.loggedInUid.toString() }

        val instance = ActionQueue.withRoomStore(
            context = app,
            handlers = mapOf(
                PixivActionTypes.ILLUST_BOOKMARK to IllustBookmarkHandler(isOnline),
                PixivActionTypes.NOVEL_BOOKMARK to NovelBookmarkHandler(isOnline),
                PixivActionTypes.USER_FOLLOW to UserFollowHandler(isOnline),
                // Compatibility handler only drains owner-scoped rows written by old builds.
                PixivActionTypes.USER_ONLINE to UserOnlineHandler(),
            ),
            policy = QueuePolicy(minGapMs = MIN_GAP_MS),
            // 未登录时只睡不发。否则退登状态下一整队请求会全部 401，
            // 白白烧完重试次数把用户真实的收藏意图变成终态失败。
            //
            // 没网时同样只睡不发：请求发出去也只会 IOException，而按默认参数 5 次重试
            // 加起来只撑得住 7.5 分钟 —— 坐一趟地铁回来，用户排队的收藏已经被烧成终态
            // 失败并回滚了，而「离线也不丢」正是这个队列存在的理由。真在飞行途中掉线的
            // 那一条由 handler 判成「不计入尝试次数」兜底（见 toActionOutcome）。
            gate = gate,
            // 行按登录用户分账。库是跨登录态持久的：A 排队没发完的收藏，如果不认归属，
            // 会在 B 登录之后用 B 的 token 发出去，收藏进 B 的账号。
            owner = owner,
            onError = { message, t -> Timber.tag(TAG).e(t, message) },
        )
        queue = instance
        observeFailures(instance)
        feedbackScope.launch { instance.state.collect { _queueState.value = it } }
        instance.start()

        val downloads = ActionQueue.withRoomStore(
            context = app,
            handlers = mapOf(
                PixivActionTypes.NOVEL_DOWNLOAD to NovelDownloadHandler(isOnline),
                PixivActionTypes.NOVEL_SERIES_DOWNLOAD to NovelSeriesDownloadHandler(isOnline) {
                    checkNotNull(downloadQueue).enqueueAndWait(it)
                },
            ),
            databaseName = DOWNLOAD_DATABASE_NAME,
            policy = QueuePolicy(minGapMs = DOWNLOAD_MIN_GAP_MS),
            gate = gate,
            owner = owner,
            onError = { message, t -> Timber.tag(TAG).e(t, message) },
        )
        downloadQueue = downloads
        observeDownloads(downloads)
        downloads.start()

        snapshotBackfill.start(monitor)

        observeGateSignals(listOf(instance, downloads), monitor)
        pruneStaleFailures(instance)
        pruneStaleFailures(downloads)
        Timber.tag(TAG).i("action queue started, minGap=%dms", MIN_GAP_MS)
    }

    /**
     * [count] 条动作全部发完大概几分钟。节奏是本对象定的（[MIN_GAP_MS] 串行间隔），
     * 所以估算也留在这里，别让调用方去猜一个常量。
     *
     * 向上取整且至少 1，免得批量确认框上写着「约 0 分钟」。冷却和重试不算在内 ——
     * 这是下界，撞了限流只会更久。
     */
    internal fun estimatedMinutes(count: Int, gapMs: Long = MIN_GAP_MS): Int {
        val totalMs = count.toLong() * maxOf(MIN_GAP_MS, gapMs)
        return maxOf(1L, (totalMs + MS_PER_MINUTE - 1) / MS_PER_MINUTE).toInt()
    }

    internal fun estimatedSeconds(count: Int, gapMs: Long = MIN_GAP_MS): Int {
        val effectiveGapMs = maxOf(MIN_GAP_MS, gapMs)
        return maxOf(1L, (count.coerceAtLeast(1).toLong() * effectiveGapMs + 999L) / 1_000L).toInt()
    }

    internal fun enqueue(request: ActionRequest) {
        val instance = queue
        if (instance == null) {
            // 只可能发生在 start 之前就有人点了收藏，正常启动顺序下不会走到。
            Timber.tag(TAG).w("enqueue before start, dropped: %s", request.dedupeKey)
            return
        }
        instance.enqueue(request)
    }

    internal fun enqueueDownload(request: ActionRequest) {
        val instance = downloadQueue
        if (instance == null) {
            Timber.tag(TAG).w("download enqueue before start, dropped: %s", request.dedupeKey)
            return
        }
        instance.enqueue(request)
    }

    /**
     * 闸门条件恢复时立刻踢一脚队列。
     *
     * 不踢的话只能等兜底轮询（[QueuePolicy.idlePollMs]，60 秒）：网络刚回来 / 刚登录完，
     * 用户看着一排红心却要再等一分钟才真的发出去，而这恰恰是最可能被系统回收进程的时刻。
     *
     * 用 [ActionQueue.kick] 而不是 `resume()`：后者还会清掉暂停标志，等于让一次网络抖动
     * 顺手解除用户主动按下的暂停。这里要的只是「重新看一眼队列」。
     */
    private fun observeGateSignals(instances: List<ActionQueue>, monitor: NetworkMonitor) {
        feedbackScope.launch {
            monitor.observeConnectivity.collect { online ->
                if (online) instances.forEach { it.kick() }
            }
        }
        // 登录 / 换账号：owner 变了，队列要重新按新账号取行。
        feedbackScope.launch {
            withContext(Dispatchers.Main) {
                SessionManager.loggedInAccount.observeForever { instances.forEach { it.kick() } }
            }
        }
    }

    /**
     * 清掉上个进程留下的终态失败行。
     *
     * 它们的乐观状态活在内存里的 ObjectPool 中，随进程一起没了 —— 重启后界面上的收藏态
     * 本来就是服务端的真值，这些行既回滚不了也没人会去看，只会带着最长 500 字的错误文本
     * 一直堆在库里。live 的失败行由 [handleFailure] 处理完立刻删掉。
     */
    private fun pruneStaleFailures(instance: ActionQueue) {
        feedbackScope.launch {
            try {
                val removed = instance.clearFailed()
                if (removed > 0) Timber.tag(TAG).i("pruned %d stale failed actions", removed)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.tag(TAG).e(t, "prune stale failures failed")
            }
        }
    }

    /**
     * 订阅执行结果：成功时补埋点，终态失败时回滚乐观更新。
     *
     * 必须排在 [ActionQueue.start] **之前**，而且要 [CoroutineStart.UNDISPATCHED]：
     * [ActionQueue.events] 没有 replay，事件落在没有订阅者的空档里就是永久丢失 ——
     * 界面不回滚，行也不会被 forget 掉。普通 launch 只是「把协程排进 Default 派发队列」，
     * 调用返回时收集者往往还没注册上，先后顺序等于没保证；UNDISPATCHED 会就地把协程体跑到
     * 第一个挂起点，也就是 collect 真正把自己挂进 SharedFlow 之后才返回。
     *
     * 只有 [ActionEvent.Failed] 才回滚：[ActionEvent.Retrying] 之后还会再试，
     * 那时回滚会让界面上的爱心来回跳。
     *
     * 每条事件单独 try/catch —— 一条处理不了的事件（比如版本回退后读到的旧 payload）
     * 不能把整个订阅带走，否则这个进程剩下的时间里所有失败都不再回滚也不再提示。
     */
    private fun observeFailures(instance: ActionQueue) {
        feedbackScope.launch(start = CoroutineStart.UNDISPATCHED) {
            instance.events.collect { event ->
                try {
                    when (event) {
                        is ActionEvent.Succeeded -> withContext(Dispatchers.Main) { report(event) }
                        is ActionEvent.Failed -> {
                            Timber.tag(TAG).w(
                                "action failed: type=%s reason=%s superseded=%b",
                                event.action.type, event.reason, event.supersededByPending,
                            )
                            try {
                                withContext(Dispatchers.Main) { handleFailure(event) }
                            } finally {
                                // 反馈做没做成，这一行都没有别的用处了 —— 必须在 finally 里删。
                                // 放在 handleFailure 之后的话，它一抛异常这行就以 FAILED 留在库里，
                                // 一直堆到下次进程启动才被 pruneStaleFailures 收走。
                                instance.forget(event.action.id)
                            }
                        }
                        else -> Unit
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Timber.tag(TAG).e(t, "handling queue event failed")
                }
            }
        }
    }

    /**
     * 下载队列的反馈（进度 / 结果 toast）。订阅时机与逐条兜底的理由同 [observeFailures]；
     * 失败行同样处理完就删 —— 下载没有可回滚的乐观状态，留着也没人看。
     */
    private fun observeDownloads(instance: ActionQueue) {
        val feedback = NovelDownloadFeedback(app)
        feedbackScope.launch(start = CoroutineStart.UNDISPATCHED) {
            instance.events.collect { event ->
                try {
                    try {
                        if (event is ActionEvent.Failed) analytics.novelDownloadFailed(event.cause)
                        withContext(Dispatchers.Main) { feedback.onEvent(event) }
                    } finally {
                        if (event is ActionEvent.Failed) instance.forget(event.action.id)
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Timber.tag(TAG).e(t, "handling download event failed")
                }
            }
        }
    }

    /**
     * 服务端确认之后才上报。
     *
     * 不能在点击时就报：那条动作还可能因为 429 打满重试、作品已删除等原因终态失败并被回滚，
     * 而埋点一旦发出去就撤不回来（协议里没有反向事件），社区热度榜就会按一堆从未发生过的
     * 收藏来排序。发现画像（[ProfileManager]）同理 —— 它决定后续推荐，喂进去的必须是真的
     * 发生过的行为。
     */
    private suspend fun report(event: ActionEvent.Succeeded) {
        val action = event.action
        when (action.type) {
            PixivActionTypes.ILLUST_BOOKMARK -> {
                val payload = action.parsePayload<BookmarkPayload>() ?: return unparsable(action)
                if (payload.bookmark) action.owner.toLongOrNull()?.let { referralActivityReporter?.onBookmark(it) }
                // meta 兜底链:Illust 池 → API。
                // 队列化之前(4.8.3)点击路径自带 API 兜底;收编进队列后只读 Illust 池,
                // 池里没有的收藏事件全部无 meta 上报,操作记录页整页读不出条目(#1010),
                // 且 manga 因取不到 type 全被误报成 illust。
                val illust = ObjectPool.get<Illust>(payload.id).value
                val fetched = if (illust == null && !payload.skipMetaFetch) {
                    withContext(Dispatchers.IO) {
                        runCatching { Client.appApi.getIllust(payload.id).illust }.getOrNull()
                    }
                } else null
                // pixiv 把漫画存成 type == "manga" 的 illust，按语义目标分开埋点。
                val type = illust?.type ?: fetched?.type
                analytics.bookmarkConfirmed(
                    AnalyticsClassifiers.contentTypeOf(type),
                    add = payload.bookmark,
                    restrict = payload.restrict,
                    method = payload.origin?.method,
                    surface = payload.origin?.surface,
                )
                val target = if (type == "manga") {
                    EventReporter.Target.MANGA
                } else {
                    EventReporter.Target.ILLUST
                }
                eventReporter.report(
                    if (payload.bookmark) EventReporter.Type.BOOKMARK else EventReporter.Type.UNBOOKMARK,
                    target,
                    payload.id,
                    illust ?: fetched,
                )
                // 画像只吃 Illust（要读 tags 和作者）。池里没有就跳过：进程重启后
                // 补发的那条本来就没有 bean 可读，漏一次画像强化远好过为它多打一次网络。
                if (payload.bookmark && isActionOwnedByCurrentSession(action)) {
                    ObjectPool.get<Illust>(payload.id).value?.let(profileManager::onBookmarkIllust)
                }

                // 事件驱动：收藏被服务端确认成功后再触发自动快照。
                // 此时读取 ObjectPool 里的值已经是“本地乐观态 == 服务端确认态”，
                // 不再与队列竞争数据；只有单点收藏/按标签收藏的 payload 才带 autoSnapshot。
                if (payload.bookmark && payload.autoSnapshot) {
                    val confirmed = ObjectPool.get<Illust>(payload.id).value
                        ?.takeIf { it.is_bookmarked == true }
                        ?: (illust ?: fetched)?.takeIf { it.is_bookmarked == true }
                    confirmed?.let(AutoSnapshotEngine::onBookmarkConfirmed)
                }

                // 收藏镜像的本地维护。**在这里而不是点击时**，理由和上面的埋点一样：
                // 队列还可能因为 429 打满重试或作品已删除而终态失败并回滚，那时镜像里
                // 就会多出一条服务端根本不存在的收藏。
                // 这条路径承担了「同步完成过一次，以后只维护」的大半：用户在 app 里的
                // 每一次收藏/取消都直接改本地表，一次网络请求都不用多打。
                syncBookmarkMirror(
                    MirrorContentType.ILLUST,
                    payload,
                    illustOrNull = illust ?: fetched,
                    novelOrNull = null,
                )
            }

            PixivActionTypes.NOVEL_BOOKMARK -> {
                val payload = action.parsePayload<BookmarkPayload>() ?: return unparsable(action)
                if (payload.bookmark) action.owner.toLongOrNull()?.let { referralActivityReporter?.onBookmark(it) }
                // 统一 Novel 池命中优先，进程重启后的补发再走 API 兜底。
                val novel = ObjectPool.get<Novel>(payload.id).value
                    ?: if (!payload.skipMetaFetch) {
                        withContext(Dispatchers.IO) {
                            runCatching { Client.appApi.getNovel(payload.id).novel }.getOrNull()
                        }
                    } else null
                analytics.bookmarkConfirmed(
                    Analytics.ContentType.NOVEL,
                    add = payload.bookmark,
                    restrict = payload.restrict,
                    method = payload.origin?.method,
                    surface = payload.origin?.surface,
                )
                eventReporter.report(
                    if (payload.bookmark) EventReporter.Type.BOOKMARK else EventReporter.Type.UNBOOKMARK,
                    EventReporter.Target.NOVEL,
                    payload.id,
                    novel,
                )
                syncBookmarkMirror(
                    MirrorContentType.NOVEL,
                    payload,
                    illustOrNull = null,
                    novelOrNull = novel,
                )
            }

            PixivActionTypes.USER_FOLLOW -> {
                val payload = action.parsePayload<FollowPayload>() ?: return unparsable(action)
                val canApplyToCurrentSession =
                    isActionOwnedByCurrentSession(action) && !isSuperseded(event)
                if (payload.visibilityOnly) {
                    // 只是换了可见性，不是新关注：不埋点、不再给画像加一次关注分，镜像换书架即可。
                    if (canApplyToCurrentSession) {
                        FollowVisibility.writeLocal(payload.userId, payload.restrict)
                        syncFollowMirror(payload)
                    }
                    return
                }
                // reportFollowUser 自己做 ObjectPool 命中→getUserProfile 兜底的解析，
                // 调用方不用先把 User 取到手 —— 省掉了 UActivity 里那次「等 profile 回来
                // 才敢关注」的等待，那期间页面被销毁的话意图就丢了。
                if (payload.skipMetaFetch) {
                    eventReporter.report(
                        if (payload.follow) EventReporter.Type.FOLLOW else EventReporter.Type.UNFOLLOW,
                        EventReporter.Target.USER,
                        payload.userId,
                        ObjectPool.current<User>(payload.userId)?.takeIf { it.exist() },
                    )
                } else {
                    eventReporter.reportFollowUser(payload.userId, payload.follow)
                }
                analytics.followConfirmed(
                    payload.follow,
                    payload.restrict,
                    method = payload.origin?.method,
                    surface = payload.origin?.surface,
                )
                // 确认事件可能晚于切号到达，只增强动作所属账号的画像。
                if (isActionOwnedByCurrentSession(action)) {
                    if (payload.follow) {
                        profileManager.onFollowUser(payload.userId)
                    } else {
                        profileManager.onUnfollowUser(payload.userId)
                    }
                }
                if (canApplyToCurrentSession) {
                    // 服务端明确确认成功：赢过飞行途中的并发读回写与池缺失，纠正池、可见性与镜像。
                    FollowVisibility.writeLocal(payload.userId, payload.restrict.takeIf { payload.follow })
                    PixivActions.writeUserFollowLocally(payload.userId, payload.follow, payload.restrict)
                    syncFollowMirror(payload)
                }
            }
        }
    }

    private fun isActionOwnedByCurrentSession(action: PendingAction): Boolean =
        action.owner.isEmpty() ||
            (SessionManager.isLoggedIn && SessionManager.loggedInUid.toString() == action.owner)

    private fun isSuperseded(event: ActionEvent.Succeeded): Boolean =
        event.supersededByPending || (queue?.hasNewerIntent(event.action) == true)

    /**
     * 关注 / 取关被确认后同步进关注镜像（与 [syncBookmarkMirror] 同一个理由放在确认之后）。
     *
     * 关注要一份完整的 [User]（有昵称或账号）才能入库；池里没有就放弃这一条，下一次增量维护会在表头扫到它。
     */
    private fun syncFollowMirror(payload: FollowPayload) {
        if (!payload.follow) {
            bookmarkMirror.onUnbookmarked(MirrorContentType.USER, payload.userId)
            return
        }
        val user = ObjectPool.current<User>(payload.userId)?.takeIf { it.exist() } ?: return
        bookmarkMirror.onUserFollowed(user, MirrorRestrict.ofApiValue(payload.restrict))
    }

    /**
     * 把一次已被服务端确认的收藏 / 取消收藏同步进收藏镜像表。
     *
     * - **收藏**：需要一份带 `is_bookmarked = true` 的 bean 才能入库（镜像行里存的是完整
     *   JSON，将来直接渲染卡片）。池里没有、API 也没兜到时就放弃这一条 —— 缺的那条会在
     *   下一次增量维护里被表头扫到，不值得为它专门再打一次请求。
     * - **取消**：不需要 bean，按 id 跨公开/悄悄两个书架删。
     *
     * 书架没被注册过（用户从没打开过那个收藏页）时引擎自己会忽略，这里不必判断。
     */
    private fun syncBookmarkMirror(
        contentType: MirrorContentType,
        payload: BookmarkPayload,
        illustOrNull: ceui.pixiv.api.model.Illust?,
        novelOrNull: ceui.loxia.Novel?,
    ) {
        if (!payload.bookmark) {
            bookmarkMirror.onUnbookmarked(contentType, payload.id)
            return
        }
        val restrict = MirrorRestrict.ofApiValue(payload.restrict)
        when (contentType) {
            MirrorContentType.ILLUST -> {
                val bean = ObjectPool.get<Illust>(payload.id).value ?: illustOrNull ?: return
                bookmarkMirror.onIllustBookmarked(bean.withBookmarked(true), restrict)
            }
            MirrorContentType.NOVEL -> {
                val bean = ObjectPool.get<Novel>(payload.id).value ?: novelOrNull ?: return
                bookmarkMirror.onNovelBookmarked(bean.withBookmarked(true), restrict)
            }
            // 关注不走收藏动作，见 syncFollowMirror
            MirrorContentType.USER -> Unit
        }
    }

    private fun handleFailure(event: ActionEvent.Failed) {
        if (event.supersededByPending) {
            // 用户在这条失败之前又点了一次，那条马上就要发出去。此时回滚等于用旧结果
            // 覆盖新意图，连提示都不该弹 —— 用户看到的状态就是他最后一次点的那个。
            Timber.tag(TAG).i("skip rollback, superseded: %s", event.action.dedupeKey)
            return
        }
        reportFailure(event)
        rollback(event)
    }

    /** 终态失败的 GA4 埋点。原因按 cause 分档；reason 是给用户看的本地化文案，不进埋点。 */
    private fun reportFailure(event: ActionEvent.Failed) {
        val action = event.action
        val origin = when (action.type) {
            PixivActionTypes.ILLUST_BOOKMARK, PixivActionTypes.NOVEL_BOOKMARK ->
                action.parsePayload<BookmarkPayload>()?.origin
            PixivActionTypes.USER_FOLLOW -> action.parsePayload<FollowPayload>()?.origin
            // user_online 只是兼容老版本留下的行，不是用户动作。
            else -> return
        }
        analytics.actionFailed(action.type, event.cause, origin?.surface)
    }

    /**
     * 回滚乐观更新。
     *
     * 写回用的是 [PixivActions] 里那两个「写本地状态」的函数本身，只是传相反的值 ——
     * 乐观更新要覆盖的表示（[Illust] 池条目、
     * 跨列表广播）一个都不能漏，而分成两套写法的必然结局是回滚这一侧漏掉其中一路，
     * 表现是「失败提示弹了但那颗心还红着」。
     */
    private fun rollback(event: ActionEvent.Failed) {
        val action = event.action
        when (action.type) {
            PixivActionTypes.ILLUST_BOOKMARK -> {
                val payload = action.parsePayload<BookmarkPayload>() ?: return unparsable(action)
                // 队列已经确认没有更新的意图压着（supersededByPending），这里再比一次当前值，
                // 挡的是队列之外改过状态的路径（例如详情页刚从服务端刷回了真值）。
                // 池里没有时按 null 处理照常回滚：列表条目持有的是自己的拷贝，
                // 它们只认广播，不回滚就一直红着。
                val current = currentIllustBookmarked(payload.id)
                if (current == null || current == payload.bookmark) {
                    PixivActions.writeIllustBookmarkLocally(payload.id, !payload.bookmark)
                }
                toast(R.string.v3_widget_bookmark_failed)
            }

            PixivActionTypes.NOVEL_BOOKMARK -> {
                val payload = action.parsePayload<BookmarkPayload>() ?: return unparsable(action)
                // 与插画那支同一套守卫与同一个写入函数（含 LIKED_NOVEL 广播，小说列表条目
                // 持有的是自己的拷贝、只认广播）。守卫不通过时连广播也不发 —— 那说明状态
                // 已经被队列之外的路径改过，再拨一次等于用旧结果覆盖服务端刚刷回的真值。
                val current = ObjectPool.get<Novel>(payload.id).value?.is_bookmarked
                if (current == null || current == payload.bookmark) {
                    PixivActions.writeNovelBookmarkLocally(payload.id, !payload.bookmark)
                }
                toast(R.string.v3_widget_bookmark_failed)
            }

            PixivActionTypes.USER_FOLLOW -> {
                val payload = action.parsePayload<FollowPayload>() ?: return unparsable(action)
                if (payload.visibilityOnly) {
                    // 关注本身没动过，只有可见性要退回「不知道」—— 回滚成取关就把人弄丢了。
                    FollowVisibility.clearLocal(payload.userId)
                    Common.showToast(app.getString(R.string.msg_operation_fail, event.reason))
                    return
                }
                val currentFollowed = ObjectPool.currentUserFollowed(payload.userId)
                // 与收藏那支同样的守卫：当前关注态已经不是我们乐观写进去的那个值时就别动它
                // （提示照弹 —— 用户仍然需要知道这次关注没成）。
                if (currentFollowed == null || currentFollowed == payload.follow) {
                    // 这次操作作废，本地记的可见性一并退回「不知道」——原来是公开还是私密
                    // 从没随请求带出去过，留空让下次 user/follow/detail 重新填，好过猜一个。
                    FollowVisibility.clearLocal(payload.userId)
                    PixivActions.writeUserFollowLocally(payload.userId, !payload.follow)
                }
                Common.showToast(app.getString(R.string.msg_operation_fail, event.reason))
            }
        }
    }

    /** 这幅作品当前的收藏态；不在池里时返回 null。 */
    private fun currentIllustBookmarked(illustId: Long): Boolean? =
        ObjectPool.get<Illust>(illustId).value?.is_bookmarked

    /**
     * payload 解析不了时的统一出口 —— 只可能是版本回退后读到了新版写入的 json。
     *
     * 执行侧对同一份 payload 已经判过终态失败（见 [parsePayload]），反馈侧必须用同一个宽容的
     * 解析：裸 `fromJson` 会在处理这条失败时自己抛出去，那样既不回滚也不提示，乐观 UI 就永久
     * 停在错误状态了。回滚不了也没关系 —— 界面上的收藏态本来就会在下次从服务端刷新时被纠正。
     */
    private fun unparsable(action: PendingAction) {
        Timber.tag(TAG).e(
            "unparsable payload, skipping feedback: type=%s id=%d",
            action.type,
            action.id,
        )
    }

    private fun toast(resId: Int) {
        Common.showToast(app.getString(resId))
    }

    private companion object {
        const val TAG = "PixivActionQueue"

        /** pixiv 对收藏/关注的速率限制没有公开文档，2 秒是实测不触发 429 的保守值。 */
        const val MIN_GAP_MS = 2_000L

        /** 小说正文抓取的间隔，沿用原批量下载实测不触发 429 的 1.5 秒。 */
        const val DOWNLOAD_MIN_GAP_MS = 1_500L

        const val DOWNLOAD_DATABASE_NAME = "novel_download_queue.db"

        const val MS_PER_MINUTE = 60_000L
    }
}
