package ceui.pixiv.config

import android.os.SystemClock
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import ceui.lisa.BuildConfig
import ceui.pixiv.shaftapi.AppConfigResponse
import ceui.pixiv.shaftapi.CloudTranslateEngine
import ceui.pixiv.shaftapi.WorkHarvestConfig
import ceui.pixiv.api.Client
import ceui.pixiv.auth.DebugAppAuthorization
import ceui.pixiv.shaftapi.Nana7miPlan
import ceui.pixiv.push.InAppPushArrival
import com.google.gson.Gson
import ceui.pixiv.session.SessionManager
import com.tencent.mmkv.MMKV
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import timber.log.Timber
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 冷启动向 pixshaft-api 拉一次的基础配置（`GET /v1/config`）：借号搜索总开关 + 订阅档位。
 *
 * 存在的意义是让服务端能在不发版的前提下关掉一个客户端功能，所以设计上只守两条：
 *
 * 1. **调用方永远不等网络。** 值先从 MMKV 读上一次的结果（首帧就有确定答案），拉取在后台
 *    跑完再覆盖。读接口是纯内存字段。
 * 2. **业务开关只有服务端明确说话才改。** 超时、5xx、字段缺失都保留上一次已知值，绝不因为
 *    一次网络抖动就把用户手里已经在用的功能掀掉。
 *
 * 请求体协议能力是例外：`nana7miRequestIdEnabled` 缺失本身就说明对面是老服务端，必须保持
 * false，且不落本地缓存；否则新 APK 会给旧版严格的 `/nana` 多发一个字段并收到 400。
 *
 * 从没成功拉到过时（首次安装、或服务端一直不可达）默认是**关**：这些开关管的是灰度中的功能，
 * 没拿到许可就不开，而不是先开着等服务端来喊停。
 *
 * uid 是灰度分桶键：服务端按它决定白/黑名单和灰度桶。因此登录态变化后要重拉一次，否则「这个
 * uid 该不该开」要等到下次冷启动才知道；这件事由 [nana7miSearchEnabled] 的读取顺带触发，不用
 * 在登录流程里另挂钩子。
 *
 * 进程级服务：由 Hilt 以 @Singleton 构造并经 [ceui.pixiv.services.ServicesProvider] 暴露，
 * 构造不做任何 IO，真正的读缓存 / 拉取从 [start] 开始。
 */
@Singleton
class RemoteAppConfig @Inject constructor() {

    private val initialized = AtomicBoolean(false)
    private val fetching = AtomicBoolean(false)
    private val authorizationRevision = AtomicLong()
    private val planLock = Any()
    private var planRevision = 0L
    private val planListeners = CopyOnWriteArraySet<(Nana7miPlan?, Boolean) -> Unit>()
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
                CoroutineExceptionHandler { _, error ->
                    Timber.tag(TAG).e(error, "remote config worker crashed")
                },
    )

    private val store: MMKV by lazy { MMKV.mmkvWithID(MMKV_ID) }

    @Volatile
    private var nana7miSearch = DEFAULT_NANA7MI_SEARCH

    /** 云翻译代理开关（服务端 `cloudTranslateEnabled`）。缓存规矩同 [nana7miSearch]：是开关，拿不到就沿用旧值。 */
    @Volatile
    private var cloudTranslate = DEFAULT_CLOUD_TRANSLATE

    /** 云翻译当前引擎（厂商 + 模型），纯展示；不分 uid，全局一份。 */
    @Volatile
    private var cloudTranslateEngine: CloudTranslateEngine? = null

    /**
     * 请求幂等协议不是功能开关，也不持久化。只有本进程从当前服务端明确看到 true 才启用；
     * 老服务端缺字段时立即保持/恢复 false，确保请求体仍是它接受的旧契约。
     */
    @Volatile
    private var nana7miRequestId = false

    /**
     * 借号搜索绕过一级缓存协议能力（`/v1/account/nana7mi/search-cache/bypass`），不持久化。
     * 仅在本进程从服务端明确看到 true 时启用，缺字段时 fail-closed 保持 false。
     */
    @Volatile
    private var nana7miSearchCacheBypass = false

    /**
     * 借号来源请求体字段协议（`source`/`app`、`borrowSource`/`borrowApp`），同样不是功能开关、
     * 不持久化。只有本进程从当前服务端明确看到 true 才写入请求体（覆盖进 HMAC）；老服务端缺字段时
     * 保持 false，HTTP 头 `X-Borrow-Source`/`X-Borrow-App` 仍照常发送。
     */
    @Volatile
    private var nana7miSource = false

    /**
     * 这个 uid 的订阅档位，null = 还不知道。
     *
     * 和上面那个开关的缓存规矩**不一样**，因为它不是开关：
     *  - 开关拿不到就沿用旧值（网络抖动不该关掉用户正在用的功能）；
     *  - 档位是会**到期**的，沿用一份过期的缓存就是在骗人。所以持久化的那份带着到期时间，
     *    读出来先过一遍 [Nana7miPlan.ownedExpiresAt]，过期的直接当没有。
     *
     * 真正的读数还是以额度接口（`/v1/account/nana7mi/quota`）当场返回的为准，这里只负责让
     * 冷启动的第一帧就有一个答案。
     */
    @Volatile
    private var plan: Nana7miPlan? = null

    /** [plan] 里现在装的是哪个 uid 的订阅档位；切号或登出时不能把上一个账号的 PRO/MAX 借给下一个账号。 */
    @Volatile
    private var planForUid: Long? = null

    /**
     * App 推介计划在服务端开着。
     *
     * 只影响**入口要不要出现** —— 活动关着时侧边栏那一行就不该在，而不是点进去看见
     * 一页「暂未开放」。真正的判定全在服务端，这个开关骗不到任何奖励。
     */
    @Volatile
    private var referral = DEFAULT_REFERRAL
    @Volatile
    private var rankGate = DEFAULT_RANK_GATE

    /** 列表作品元数据两阶段采集开关与阈值；默认关闭，直到服务端 `/v1/config` 显式下发。 */
    @Volatile
    private var workHarvest = WorkHarvestConfig(enabled = false)
    private val referralLive = MutableLiveData<Boolean>()
    val referralEnabledLive: LiveData<Boolean> get() = referralLive

    private val planLive = MutableLiveData<Nana7miPlan?>()

    /**
     * 档位变化的通知口。
     *
     * 侧边栏徽章必须观察它，不能只在「账号变化」时绑一次：冷启动这次配置是**异步**回来的，
     * 等它落地时账号那个 observer 早就跑完了 —— 首装的人于是永远看不到徽章，买了订阅的人
     * 要等下一次冷启动。刚买完从用量页退回来那次回写也走这里。
     */
    val nana7miPlanLive: LiveData<Nana7miPlan?>
        get() = planLive

    /**
     * 供新 Kotlin 服务（如 `PlanEntitlements`）订阅档位与门控开关变化，避免在同文件混用 LiveData 与 Flow。
     * 注册不会立即重放，调用方通过 [nana7miPlan] 与 [rankGateEnabled] 取初值；回调在锁外触发，可能在任意线程。
     */
    fun addPlanListener(listener: (Nana7miPlan?, Boolean) -> Unit) {
        planListeners += listener
    }

    fun removePlanListener(listener: (Nana7miPlan?, Boolean) -> Unit) {
        planListeners -= listener
    }

    private fun notifyPlanListeners(current: Nana7miPlan?, rankGateEnabled: Boolean) {
        for (listener in planListeners) {
            listener(current, rankGateEnabled)
        }
    }

    private val pushLive = MutableLiveData<InAppPushArrival?>()

    /**
     * 这次拉取捎回来的应用内推送（服务端 `inapp-push.js`），MainActivity 观察它弹一次框。
     *
     * 故意**不落 MMKV**：推送是「没回执过的才下发」，这台设备没展示成功（进程死了、没登录
     * 到首页）服务端下次冷启动会再给；落了缓存反而要自己处理过期和已读。LiveData 会对新
     * observer 重放最后一个值（转屏重建 Activity 那次），去重交给 [ceui.pixiv.push.InAppPushCenter]
     * 的本地已看名单。
     */
    val inAppPushLive: LiveData<InAppPushArrival?>
        get() = pushLive

    /** 最近一次成功拉取所用的 uid（0 = 未登录）；和当前登录态不一致就说明该重拉了。 */
    @Volatile
    private var fetchedForUid: Long? = null

    /** [nana7miSearch] 里现在装的是哪个 uid 的答案。灰度桶按 uid 分，不能张冠李戴。 */
    @Volatile
    private var valueForUid: Long? = null

    /** 最近一次失败的 uid 和时刻（[SystemClock.elapsedRealtime]，改系统时间不受影响）。 */
    @Volatile
    private var failedForUid: Long? = null

    @Volatile
    private var lastFailureAt: Long = 0L

    /**
     * 非会员借号走官方人气排序的总开关。关掉时搜索回到借号功能上线前的行为
     * （直接 popular-preview），不是把人气排序整个变成错误。
     *
     * 读它可能顺带在后台补一次拉取（见 [refreshIfStale]），但绝不阻塞调用方。
     */
    val nana7miSearchEnabled: Boolean
        get() {
            // Lite 是编译时硬隔离。即使旧缓存曾经写入 true、服务端配置错误或网络请求尚未
            // 返回，也不能给 Google/Lite 包一个借号窗口。
            if (BuildConfig.IS_LITE) return false
            refreshIfStale()
            return nana7miSearch
        }

    val nana7miRequestIdEnabled: Boolean
        get() {
            if (BuildConfig.IS_LITE) return false
            refreshIfStale()
            return nana7miRequestId
        }

    val nana7miSearchCacheBypassEnabled: Boolean
        get() = nana7miSearchEnabled && nana7miRequestIdEnabled && nana7miSearchCacheBypass

    val nana7miSourceEnabled: Boolean
        get() {
            if (BuildConfig.IS_LITE) return false
            refreshIfStale()
            return nana7miSource
        }

    /**
     * 云翻译（PixShaft 服务器代理的 AI 翻译）在服务端开着。这是服务端的总开关，不是用户偏好；
     * 用户自己那只开关在 `Settings.cloudTranslateEnabled`，两者都开才走云翻译（见 CloudTranslator）。
     * Lite 不排除：翻译不碰借来的账号，Play 渠道也能用。
     */
    val cloudTranslateEnabled: Boolean
        get() {
            refreshIfStale()
            return cloudTranslate
        }

    /**
     * 推介计划开着没有。Lite 恒为 false：奖励是 PRO 天数，而 Lite 连档位都拿不到，
     * 给它一个通向自己没有的东西的入口只是在浪费用户的一次点击。
     */
    val referralEnabled: Boolean
        get() {
            if (BuildConfig.IS_LITE) return false
            refreshIfStale()
            return referral
        }

    /**
     * 发现页榜单分级预览门控开关：默认关（首装未拉到 `/v1/config` 或服务端未显式开启前不感知门控），
     * 仅在服务端显式下发 `rankGateEnabled=true` 时开启，并在下发 `false` 时远程关停。Lite 渠道恒为 false。
     */
    val rankGateEnabled: Boolean
        get() {
            if (BuildConfig.IS_LITE) return false
            val uid = SessionManager.loggedInUid
            if (initialized.get() && valueForUid != uid) {
                loadCached(uid)
            }
            refreshIfStale()
            return rankGate
        }

    /** 设置页和用量页展示用的「OpenAI · gpt-5.4-mini」；没拉到过就是 null，别画空标签。 */
    val cloudTranslateEngineInfo: CloudTranslateEngine?
        get() {
            refreshIfStale()
            return cloudTranslateEngine
        }

    /**
     * 列表作品两阶段采集配置。Lite 恒为关闭；老服务端未下发时默认关闭。
     */
    val workHarvestConfig: WorkHarvestConfig
        get() {
            if (BuildConfig.IS_LITE) return DISABLED_WORK_HARVEST
            refreshIfStale()
            return workHarvest
        }

    /**
     * 当前登录账号的订阅档位；没拉到过、未登录、或缓存已过期都是 null。
     *
     * null 是「不知道」，**不是「免费用户」** —— 拿它去判断该不该显示付费入口没问题，
     * 拿它去断言「这人没付钱」会冤枉刚装完还没拉到配置的订户。
     */
    val nana7miPlan: Nana7miPlan?
        get() {
            if (BuildConfig.IS_LITE) return null
            val uid = SessionManager.loggedInUid
            if (initialized.get() && planForUid != uid) {
                loadCached(uid)
            }
            refreshIfStale()
            if (uid <= 0L) return null
            return plan?.takeIf { planForUid == uid }
        }

    /**
     * 用一份更新的档位覆盖缓存。
     *
     * 额度接口（`/v1/account/nana7mi/quota`）每次都会捎回服务端此刻认的档位，比冷启动
     * 拉的那份新。刚买完订阅的人第一件事就是去用量页看，回写一下，抽屉里的徽章立刻就对了，
     * 不用等下一次冷启动。
     *
     * 只认当前登录账号的：切号后回来的旧响应不能盖到新账号头上。
     */
    fun updateNana7miPlan(uid: Long, incoming: Nana7miPlan?) {
        if (!initialized.get() || uid <= 0L) return
        var notify: Pair<Nana7miPlan?, Boolean>? = null
        synchronized(planLock) {
            if (uid != SessionManager.loggedInUid) return
            planRevision++
            val applied = applyPlanLocked(uid, incoming)
            notify = applied to rankGate
        }
        notify?.let { (currentPlan, gateEnabled) ->
            notifyPlanListeners(currentPlan, gateEnabled)
        }
    }

    /**
     * 服务端当场说了「关了」（翻译路由回 503 `translate_disabled`）：立刻把内存和缓存里的开关翻掉，
     * 让下一次翻译直接退回 Google，不用等下次冷启动。只认当前登录账号，切号后回来的旧响应不作数。
     */
    fun markCloudTranslateDisabled(uid: Long) {
        if (uid != SessionManager.loggedInUid) return
        cloudTranslate = false
        runCatching { store.putBoolean(translateKey(uid), false) }
        Timber.tag(TAG).i("cloud translate switched off by server uid=%d", uid)
    }

    /** 服务端对采集接口返回 503 harvest_disabled / 404 时立即静音，避免重复无效请求。 */
    fun markWorkHarvestDisabled() {
        workHarvest = DISABLED_WORK_HARVEST
        runCatching { store.putString(KEY_WORK_HARVEST_CONFIG, gson.toJson(DISABLED_WORK_HARVEST)) }
        Timber.tag(TAG).i("work harvest switched off by server")
    }

    /** 冷启动调用一次（幂等）。必须在 MMKV.initialize 和 SessionManager.initialize 之后。 */
    fun start() {
        if (!initialized.compareAndSet(false, true)) return
        // 同步读，让首帧就有确定答案；一次 mmap 读，不值得为它排一次调度。
        loadCached(SessionManager.loggedInUid)
        if (BuildConfig.DEBUG) {
            scope.launch {
                DebugAppAuthorization.changes.map { it?.takeIf { grant -> grant.currentState == "active" }?.id }
                    .distinctUntilChanged().collect {
                        authorizationRevision.incrementAndGet()
                        fetchedForUid = null
                        failedForUid = null
                        refreshIfStale()
                    }
            }
        }
        refreshIfStale()
    }

    /**
     * 把 [uid] 上次的已知答案搬进内存；这个 uid 没缓存过就是默认值（关）。
     *
     * 缓存**按 uid 分键**：服务端的灰度桶是按 uid 算的，A 号拿到的 true 不代表 B 号也该开。
     * 共用一个 key 的话，多账号用户切到 B 再冷启动，会在拉取返回前拿着 A 的许可去借号——正是
     * 这个开关要拦的事。分键还顺带让切回旧账号时立刻恢复它自己的答案。
     */
    private fun loadCached(uid: Long) {
        if (valueForUid == uid && planForUid == uid) return
        val nextNana7miSearch = if (BuildConfig.IS_LITE) {
            false
        } else {
            runCatching {
                store.getBoolean(cacheKey(uid), DEFAULT_NANA7MI_SEARCH)
            }.getOrDefault(DEFAULT_NANA7MI_SEARCH)
        }
        val nextCloudTranslate = runCatching {
            store.getBoolean(translateKey(uid), DEFAULT_CLOUD_TRANSLATE)
        }.getOrDefault(DEFAULT_CLOUD_TRANSLATE)
        val nextReferral = !BuildConfig.IS_LITE && runCatching {
            store.getBoolean(referralKey(uid), DEFAULT_REFERRAL)
        }.getOrDefault(DEFAULT_REFERRAL)
        val nextRankGate = !BuildConfig.IS_LITE && runCatching {
            store.decodeBool(rankGateKey(uid), DEFAULT_RANK_GATE)
        }.getOrDefault(DEFAULT_RANK_GATE)
        val nextEngine = runCatching {
            store.getString(KEY_CLOUD_TRANSLATE_ENGINE, null)
                ?.let { gson.fromJson(it, CloudTranslateEngine::class.java) }
        }.getOrNull()
        val nextWorkHarvest = if (BuildConfig.IS_LITE) {
            DISABLED_WORK_HARVEST
        } else {
            runCatching {
                store.getString(KEY_WORK_HARVEST_CONFIG, null)
                    ?.let { gson.fromJson(it, WorkHarvestConfig::class.java) }
            }.getOrNull() ?: DISABLED_WORK_HARVEST
        }
        val cachedPlan = if (BuildConfig.IS_LITE || uid <= 0L) null else loadCachedPlan(uid)
        var notify: Pair<Nana7miPlan?, Boolean>? = null
        synchronized(planLock) {
            if (valueForUid == uid && planForUid == uid) return
            nana7miSearch = nextNana7miSearch
            cloudTranslate = nextCloudTranslate
            referral = nextReferral
            val rankGateChanged = rankGate != nextRankGate
            rankGate = nextRankGate
            cloudTranslateEngine = nextEngine
            workHarvest = nextWorkHarvest
            val planSwitched = planForUid != uid
            if (planSwitched) {
                plan = cachedPlan
                planForUid = uid
                planRevision++
                planLive.postValue(plan)
            }
            valueForUid = uid
            referralLive.postValue(referral)
            if (planSwitched || rankGateChanged) {
                notify = plan to rankGate
            }
        }
        notify?.let { (currentPlan, gateEnabled) ->
            notifyPlanListeners(currentPlan, gateEnabled)
        }
        Timber.tag(TAG).d(
            "loaded cached config uid=%d nana7mi_search_enabled=%s",
            uid,
            nana7miSearch,
        )
    }

    /**
     * 登录态变了（或还没成功拉过）就在后台补一次。同一时刻只允许一个请求在飞。
     *
     * 失败后对**同一个 uid** 静默 [RETRY_COOLDOWN_MS]：这个方法挂在配置读取上，而配置是每次
     * 搜索都要读的——没有冷却的话，服务端挂掉或这条路由还没上线（404）就会变成「每搜一次发
     * 一次必然失败的请求」。冷却只按 uid 记，所以刚登录/切号要重拉时不会被上一个 uid 的失败
     * 挡住。
     */
    private fun refreshIfStale() {
        if (!initialized.get()) return
        val uid = SessionManager.loggedInUid
        if (fetchedForUid == uid) return
        if (uid == failedForUid &&
            SystemClock.elapsedRealtime() - lastFailureAt < RETRY_COOLDOWN_MS
        ) {
            return
        }
        if (!fetching.compareAndSet(false, true)) return
        val revision = authorizationRevision.get()
        scope.launch {
            try {
                // 会话中途切了账号：先把新 uid 上次的答案顶上（一次 mmap 读），别让接下来这一
                // 个网络往返期间继续用着上一个账号的许可。冷启动时 start 已经读过，这里是空转。
                loadCached(uid)
                val expectedPlanRevision = capturePlanRevision()
                val response = Client.pixshaft.appConfig(uid.takeIf { it > 0L }, BuildConfig.FLAVOR)
                if (revision == authorizationRevision.get() && uid == SessionManager.loggedInUid) {
                    apply(uid, response, expectedPlanRevision)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                // 拿不到就继续用上一次的值：这是个 kill switch，网络抖动不该改变行为。
                if (revision == authorizationRevision.get()) {
                    failedForUid = uid
                    lastFailureAt = SystemClock.elapsedRealtime()
                }
                Timber.tag(TAG).w(e, "fetch failed, keeping cached config uid=%d", uid)
            } finally {
                fetching.set(false)
                if (revision != authorizationRevision.get()) {
                    fetchedForUid = null
                    failedForUid = null
                    refreshIfStale()
                }
            }
        }
    }

    internal fun capturePlanRevision(): Long = synchronized(planLock) { planRevision }

    internal fun apply(
        uid: Long,
        response: AppConfigResponse,
        expectedPlanRevision: Long = capturePlanRevision(),
    ) {
        fetchedForUid = uid
        failedForUid = null
        // Capability negotiation is deliberately fail-closed. Unlike the
        // search kill switch below, an absent field is a real answer: this is
        // an older server, whose strict /nana body rejects requestId/source.
        nana7miSearchCacheBypass = !BuildConfig.IS_LITE && response.nana7miSearchCacheBypassEnabled == true
        nana7miRequestId = !BuildConfig.IS_LITE && response.nana7miRequestIdEnabled == true
        nana7miSource = !BuildConfig.IS_LITE && response.nana7miSourceEnabled == true
        var notify: Pair<Nana7miPlan?, Boolean>? = null
        synchronized(planLock) {
            var rankGateChanged = false
            response.rankGateEnabled?.let { on ->
                val next = !BuildConfig.IS_LITE && on
                if (rankGate != next) {
                    rankGate = next
                    rankGateChanged = true
                }
                runCatching { store.encode(rankGateKey(uid), rankGate) }
            }
            val planApplied = if (planRevision == expectedPlanRevision && uid == SessionManager.loggedInUid) {
                planRevision++
                applyPlanLocked(uid, response.plan)
                true
            } else {
                Timber.tag(TAG).d(
                    "skip stale fetched plan uid=%d expectedRev=%d actualRev=%d",
                    uid,
                    expectedPlanRevision,
                    planRevision,
                )
                false
            }
            if (planApplied || rankGateChanged) {
                val activePlan = plan?.takeIf { planForUid == SessionManager.loggedInUid }
                notify = activePlan to rankGate
            }
        }
        notify?.let { (currentPlan, gateEnabled) ->
            notifyPlanListeners(currentPlan, gateEnabled)
        }
        // 推送和档位一样只给签了名的登录用户；Lite 连 plan 都拿不到，推送也一并屏蔽。
        val push = if (BuildConfig.IS_LITE || uid <= 0L) null else response.push
        pushLive.postValue(push?.let { InAppPushArrival(uid, it) })
        if (push != null) Timber.tag(TAG).i("in-app push arrived uid=%d id=%s", uid, push.id)
        // 和下面的搜索开关同一条规矩：服务端没说就沿用旧值。老服务端没这个字段，
        // 客户端于是一直停在默认的关 —— 不会去打一条它没宣告过的路由。
        response.cloudTranslateEnabled?.let { on ->
            cloudTranslate = on
            runCatching { store.putBoolean(translateKey(uid), on) }
        }
        // 引擎名跟着开关走：服务端开着就给，关着就是 null；缺失（老服务端）保留旧值。
        if (response.cloudTranslateEnabled != null) {
            cloudTranslateEngine = response.cloudTranslateEngine
            runCatching {
                if (cloudTranslateEngine == null) store.removeValueForKey(KEY_CLOUD_TRANSLATE_ENGINE)
                else store.putString(KEY_CLOUD_TRANSLATE_ENGINE, gson.toJson(cloudTranslateEngine))
            }
        }
        // 推介入口：服务端没说（老服务端）就保留旧值，默认关。活动是要发钱的，
        // 入口不能因为「没被宣告过」就默认亮着。
        response.referralEnabled?.let { on ->
            referral = !BuildConfig.IS_LITE && on
            runCatching { store.putBoolean(referralKey(uid), referral) }
            referralLive.postValue(referral)
        }
        response.workHarvest?.let { incoming ->
            val resolved = if (BuildConfig.IS_LITE) DISABLED_WORK_HARVEST else incoming
            workHarvest = resolved
            runCatching { store.putString(KEY_WORK_HARVEST_CONFIG, gson.toJson(resolved)) }
        }
        val enabled = if (BuildConfig.IS_LITE) false else response.nana7miSearchEnabled
        if (enabled == null) {
            Timber.tag(TAG).d(
                "server has no opinion on nana7mi search, keeping %s request_id=%s source=%s",
                nana7miSearch,
                nana7miRequestId,
                nana7miSource,
            )
            return
        }
        nana7miSearch = enabled
        valueForUid = uid
        runCatching { store.putBoolean(cacheKey(uid), enabled) }
        Timber.tag(TAG).i(
            "config applied uid=%d nana7mi_search_enabled=%s request_id=%s source=%s",
            uid,
            enabled,
            nana7miRequestId,
            nana7miSource,
        )
    }

    /**
     * 档位单独走一条路：服务端**明确说了 null**（没签名 / 查不到）也要落地成 null，
     * 不能像开关那样「没意见就保留旧值」—— 那会让一个已经撤销的订阅在缓存里活下去。
     * 必须在持有 [planLock] 时调用，且由调用方在锁外分发 [notifyPlanListeners]。
     */
    private fun applyPlanLocked(uid: Long, incoming: Nana7miPlan?): Nana7miPlan? {
        val resolved = if (BuildConfig.IS_LITE) null else incoming?.takeIf { it.stillValid() }
        plan = resolved
        planForUid = uid
        // postValue：这里跑在 IO 线程上（配置是后台拉的），LiveData 只能从主线程 setValue。
        planLive.postValue(resolved)
        runCatching {
            if (resolved == null) store.removeValueForKey(planKey(uid))
            else store.encode(planKey(uid), gson.toJson(resolved))
        }
        Timber.tag(TAG).i("plan applied uid=%d owned=%s source=%s", uid, resolved?.owned, resolved?.source)
        return resolved
    }

    private fun loadCachedPlan(uid: Long): Nana7miPlan? {
        if (uid <= 0L) return null
        return runCatching {
            store.decodeString(planKey(uid), null)
                ?.let { gson.fromJson(it, Nana7miPlan::class.java) }
                ?.takeIf { it.stillValid() }
        }.getOrNull()
    }

    /**
     * 缓存里那份还算不算数。只看**买的那一档**的到期时间：计量档位可能是试运营给的，
     * 它没有到期日，跟着服务端走就行；而买的那一档过了期，本地就该忘掉它。
     */
    private fun Nana7miPlan.stillValid(): Boolean {
        val until = ownedExpiresAt ?: return true
        return until > System.currentTimeMillis()
    }

    /**
     * 账号被从本地移除：忘掉这个 uid 的私有配置缓存。
     *
     * 不删的话，同一个账号以后再登录回来会直接吃上一次留下的答案 —— 灰度搜索许可、
     * 云端翻译授权、推荐入口、订阅档位全是按 uid 分键存的，本地已经先信了旧的，
     * 服务端这次说什么都得等下一轮拉取才生效。
     *
     * `cloud_translate_engine` 是全局的、不按 uid 分键，这里不碰它。
     */
    fun forgetUid(uid: Long) {
        if (uid <= 0L) return
        runCatching {
            store.removeValueForKey(cacheKey(uid))
            store.removeValueForKey(planKey(uid))
            store.removeValueForKey(translateKey(uid))
            store.removeValueForKey(referralKey(uid))
            store.removeValueForKey(rankGateKey(uid))
        }
        var notifyRankGate: Boolean? = null
        synchronized(planLock) {
            if (fetchedForUid == uid) fetchedForUid = null
            if (failedForUid == uid) failedForUid = null
            if (planForUid == uid || valueForUid == uid) {
                plan = null
                planForUid = null
                rankGate = !BuildConfig.IS_LITE && DEFAULT_RANK_GATE
                if (valueForUid == uid) {
                    valueForUid = null
                    nana7miSearch = DEFAULT_NANA7MI_SEARCH
                    cloudTranslate = DEFAULT_CLOUD_TRANSLATE
                    referral = DEFAULT_REFERRAL
                    referralLive.postValue(referral)
                }
                planRevision++
                planLive.postValue(null)
                notifyRankGate = rankGate
            }
        }
        notifyRankGate?.let { gateEnabled ->
            notifyPlanListeners(null, gateEnabled)
        }
        Timber.tag(TAG).i("已清理账号 %d 的私有配置缓存", uid)
    }

    private fun cacheKey(uid: Long) = KEY_NANA7MI_SEARCH_PREFIX + uid

    private fun planKey(uid: Long) = KEY_NANA7MI_PLAN_PREFIX + uid

    private fun translateKey(uid: Long) = KEY_CLOUD_TRANSLATE_PREFIX + uid

    private fun referralKey(uid: Long) = KEY_REFERRAL_PREFIX + uid

    private fun rankGateKey(uid: Long) = KEY_RANK_GATE_PREFIX + uid

    private val gson by lazy { Gson() }

    private companion object {
        const val TAG = "RemoteAppConfig"
        const val MMKV_ID = "remote-app-config-v1"
        const val KEY_NANA7MI_SEARCH_PREFIX = "nana7mi_search_enabled_"
        const val KEY_NANA7MI_PLAN_PREFIX = "nana7mi_plan_"
        const val KEY_CLOUD_TRANSLATE_PREFIX = "cloud_translate_enabled_"
        const val KEY_REFERRAL_PREFIX = "referral_enabled_"
        const val KEY_RANK_GATE_PREFIX = "rank_gate_enabled_"
        const val KEY_CLOUD_TRANSLATE_ENGINE = "cloud_translate_engine"
        const val KEY_WORK_HARVEST_CONFIG = "work_harvest_config_v1"
        private val DISABLED_WORK_HARVEST = WorkHarvestConfig(enabled = false)
        // 服务端没宣告过之前不打这条路由：老服务端对它是 404。
        const val DEFAULT_CLOUD_TRANSLATE = false
        const val DEFAULT_REFERRAL = false

        // 榜单预览门控默认关，由服务端 /v1/config 显式下发 rankGateEnabled=true 动态开启。
        const val DEFAULT_RANK_GATE = false

        // 没拿到服务端许可之前不开：这是灰度中的功能，默认关比默认开安全。
        const val DEFAULT_NANA7MI_SEARCH = false
        const val RETRY_COOLDOWN_MS = 5 * 60 * 1000L
    }
}
