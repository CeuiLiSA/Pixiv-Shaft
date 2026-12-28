package ceui.pixiv.analytics

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import ceui.lisa.BuildConfig
import ceui.lisa.activities.Shaft
import ceui.lisa.helper.ThemeHelper
import ceui.lisa.utils.Params
import ceui.pixiv.config.RemoteAppConfig
import ceui.pixiv.i18n.AppLocales
import ceui.pixiv.login.PixivOAuthResult
import ceui.pixiv.session.SessionManager
import ceui.pixiv.shaftapi.Nana7miPlan
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.usage.MembershipTier
import ceui.pixiv.ui.usage.effectiveOwnedTier
import com.google.firebase.analytics.FirebaseAnalytics
import com.google.firebase.crashlytics.FirebaseCrashlytics
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Firebase Analytics（GA4）产品埋点。事件字典、参数取值和 GA4 后台要注册的自定义维度见
 * `docs/analytics-tracking-plan.md`；加事件先改那份文档，再改这里。
 *
 * ## 三路埋点各管什么
 *
 * - 这里：**产品行为的形状**——哪个页面、从哪个入口来、做了什么、成没成功，按会话 / 人群聚合着看，
 *   回答「功能有没有人用、转化掉在哪一步」。
 * - [ceui.pixiv.events.EventReporter]：社区热度榜的原始数据，带作品 id。
 * - [ceui.pixiv.actions.Nana7miSearchTelemetry]：服务端代搜的逐请求链路，带搜索词，只发自家服务端。
 *
 * 口径向它们看齐：收藏 / 关注和 EventReporter 一样**在服务端确认之后**才记（由 [ceui.pixiv.actions.PixivActionQueue]
 * 调 [bookmarkConfirmed] / [followConfirmed]），终态失败另记 [Event.ACTION_FAIL]；入口页面在点击那一刻
 * 写进队列 payload，确认时原样带出来。失败原因的取值与 Nana7mi 遥测同一套（[AnalyticsClassifiers.failureType]），
 * 两边的报表能直接对照。
 *
 * ## 隐私红线
 *
 * 1. 不发任何身份：不调 setUserId，不带 pixiv uid，不带作品 / 小说 / 用户 id。GA4 的 app_instance_id
 *    配上内容 id 就能拼出单个人的完整浏览记录。
 * 2. 不发用户输入：搜索词、评论、标签原文一律不进参数，只记「搜了几个词」这类形状。
 * 3. 不发内容分级：R-18 / AI 标记不进参数。
 *
 * ## 工程约束
 *
 * - 参数值只用本文件里的 `wire` 字面量（单测锁住了 GA4 的长度 / 字符限制），不拼动态字符串——
 *   GA4 自定义维度有基数上限，超了全进 (other)。唯一例外是 `http_<状态码>`，取值有限。
 * - 永不抛出、永不阻塞调用方：埋点坏了不能拖垮一次收藏点击。
 * - 用户在「试验性设置」里关掉 Firebase 后，SDK 自己会丢事件；这里也提前短路，省掉拼 Bundle。
 * - 失败类事件有进程级配额（[budget]）：断网时一屏几十个请求同时失败，一次批量下载能连着失败几百页，
 *   不设上限会把真实分布淹掉。
 * - 进程级服务（见 [ceui.pixiv.services.ServicesProvider]）。分两步装配，不碰冷启动首帧：
 *   [install]（onCreate 同步段）只挂页面回调；[attach]（延迟批）才取 SDK 实例，之前记下的事件先攒着、
 *   到时一并补发。
 */
@Singleton
class Analytics internal constructor(
    private val app: Context,
    private val remoteAppConfig: dagger.Lazy<RemoteAppConfig>?,
    private val testSink: ((String, Bundle) -> Unit)?,
) {
    @Inject
    constructor(
        @ApplicationContext app: Context,
        remoteAppConfig: dagger.Lazy<RemoteAppConfig>,
    ) : this(app = app, remoteAppConfig = remoteAppConfig, testSink = null)

    internal constructor(app: Context) : this(app = app, remoteAppConfig = null, testSink = null)

    /** 事件名。能对上 GA4 推荐事件的（login / search）用官方名，后台报表自带解读。 */
    object Event {
        const val ILLUST_VIEW = "illust_view"
        const val BOOKMARK = "bookmark"
        const val FOLLOW = "follow"
        const val ACTION_FAIL = "action_fail"
        const val DOWNLOAD = "download"
        const val DOWNLOAD_FAIL = "download_fail"
        const val SEARCH = FirebaseAnalytics.Event.SEARCH
        const val LOGIN_BEGIN = "login_begin"
        const val LOGIN = FirebaseAnalytics.Event.LOGIN
        const val LOGIN_FAIL = "login_fail"
        const val LOGOUT = "logout"
        const val LOAD_ERROR = "load_error"
        const val RANK_GATE_ENTRY = "rank_gate_entry"
        const val RANK_GATE_PREVIEW = "rank_gate_preview"
        const val RANK_GATE_FOOTER_VIEW = "rank_gate_footer_view"
        const val RANK_GATE_BLOCK = "rank_gate_block"
        const val RANK_UPGRADE_SHEET_VIEW = "rank_upgrade_sheet_view"
        const val RANK_UPGRADE_TIER_SELECT = "rank_upgrade_tier_select"
        const val RANK_UPGRADE_CTA_CLICK = "rank_upgrade_cta_click"
        const val RANK_UPGRADE_SHEET_DISMISS = "rank_upgrade_sheet_dismiss"
        const val SUBSCRIPTION_PAGE_VIEW = "subscription_page_view"
        const val CHECKOUT_START = "checkout_start"
        const val CHECKOUT_RESULT = "checkout_result"
        const val SUBSCRIPTION_FULFILMENT = "subscription_fulfilment"
        const val SUBSCRIPTION_CLAIM = "subscription_claim"
        const val REFERRAL_CARD_ACTIVATE = "referral_card_activate"
        const val RANK_GATE_UNLOCKED = "rank_gate_unlocked"
        const val RANK_GATE_SERVER_DENY = "rank_gate_server_deny"
        const val CORPUS_ENTRY = "corpus_entry"
        const val CORPUS_TAB_SELECT = "corpus_tab_select"
        const val CORPUS_FILTER = "corpus_filter"
        const val CORPUS_SEARCH = "corpus_search"
        const val CORPUS_FEED_RESULT = "corpus_feed_result"
        const val CORPUS_CHANNEL = "corpus_channel"
        const val CORPUS_TAG_ACTION = "corpus_tag_action"
        const val CORPUS_ARTIST_ACTION = "corpus_artist_action"
        const val CORPUS_FEED_ACTION = "corpus_feed_action"

        internal val ALL = listOf(
            ILLUST_VIEW, BOOKMARK, FOLLOW, ACTION_FAIL, DOWNLOAD, DOWNLOAD_FAIL, SEARCH,
            LOGIN_BEGIN, LOGIN, LOGIN_FAIL, LOGOUT, LOAD_ERROR,
            RANK_GATE_ENTRY, RANK_GATE_PREVIEW, RANK_GATE_FOOTER_VIEW, RANK_GATE_BLOCK,
            RANK_UPGRADE_SHEET_VIEW, RANK_UPGRADE_TIER_SELECT, RANK_UPGRADE_CTA_CLICK,
            RANK_UPGRADE_SHEET_DISMISS, SUBSCRIPTION_PAGE_VIEW, CHECKOUT_START, CHECKOUT_RESULT,
            SUBSCRIPTION_FULFILMENT, SUBSCRIPTION_CLAIM, REFERRAL_CARD_ACTIVATE,
            RANK_GATE_UNLOCKED, RANK_GATE_SERVER_DENY,
            CORPUS_ENTRY, CORPUS_TAB_SELECT, CORPUS_FILTER, CORPUS_SEARCH,
            CORPUS_FEED_RESULT, CORPUS_CHANNEL, CORPUS_TAG_ACTION,
            CORPUS_ARTIST_ACTION, CORPUS_FEED_ACTION,
        )
    }

    object Param {
        /** 内容是在哪个浏览页（推荐流 / 排行 / 搜索结果 / 作者主页…）被找到的，见 [ScreenTracker.surface]。 */
        const val SURFACE = "surface"
        const val CONTENT_TYPE = FirebaseAnalytics.Param.CONTENT_TYPE
        const val METHOD = FirebaseAnalytics.Param.METHOD
        const val ACTION = "action"
        const val NAV = "nav"
        const val VISIBILITY = "visibility"
        const val ITEM_COUNT = "item_count"
        const val SEARCH_TYPE = "search_type"
        const val QUERY_KIND = "query_kind"
        const val TRIGGER = "trigger"
        const val TERM_COUNT = "term_count"
        const val ACTION_TYPE = "action_type"
        const val REASON = "reason"
        const val RANK_ROUTE = "rank_route"
        const val REQUIRED_TIER = "required_tier"
        const val CURRENT_TIER = "current_tier"
        const val TARGET_TIER = "target_tier"
        const val ENTRY = "entry"
        const val RESULT = "result"
        const val DURATION_SEC = "duration_sec"
        const val CORPUS_SCOPE = "corpus_scope"
        const val FILTER_KEY = "filter_key"
        const val FILTER_VALUE = "filter_value"

        internal val ALL = listOf(
            SURFACE, CONTENT_TYPE, METHOD, ACTION, NAV, VISIBILITY, ITEM_COUNT, SEARCH_TYPE,
            QUERY_KIND, TRIGGER, TERM_COUNT, ACTION_TYPE, REASON,
            RANK_ROUTE, REQUIRED_TIER, CURRENT_TIER, TARGET_TIER, ENTRY, RESULT, DURATION_SEC,
            CORPUS_SCOPE, FILTER_KEY, FILTER_VALUE,
        )
    }

    /** 用户属性。GA4 上限 25 个，名字 ≤ 24 字符，值 ≤ 36 字符。 */
    object UserProp {
        const val LOGIN_STATE = "login_state"
        const val PIXIV_PREMIUM = "pixiv_premium"
        const val MEMBERSHIP_TIER = "membership_tier"
        const val APP_CHANNEL = "app_channel"
        const val THEME_MODE = "theme_mode"
        const val DETAIL_UI = "detail_ui"
        const val APP_LOCALE = "app_locale"

        internal val ALL = listOf(
            LOGIN_STATE,
            PIXIV_PREMIUM,
            MEMBERSHIP_TIER,
            APP_CHANNEL,
            THEME_MODE,
            DETAIL_UI,
            APP_LOCALE,
        )
    }

    enum class ContentType(val wire: String) {
        ILLUST("illust"),
        MANGA("manga"),
        UGOIRA("ugoira"),
        NOVEL("novel"),
        /** 批量入队：插画 / 漫画 / 动图混在一起。 */
        MIXED("mixed"),
    }

    enum class BookmarkMethod(val wire: String) {
        SINGLE("single"),
        WITH_TAGS("with_tags"),
        BULK("bulk"),
    }

    enum class FollowMethod(val wire: String) {
        MANUAL("manual"),
        /** 设置里的「收藏后自动关注作者」。 */
        AUTO_AFTER_BOOKMARK("auto_after_bookmark"),
        /** 本地关注库里的批量清理取关。 */
        BULK("bulk"),
    }

    enum class DownloadMethod(val wire: String) {
        /** 详情页 / 卡片上点的下载，单页或整部。 */
        DIRECT("direct"),
        /** 作者全部作品 / 收藏夹 / 批量选择进的下载队列。 */
        BULK("bulk"),
        /** 小说系列整部下载。 */
        SERIES("series"),
        /** 设置里的「收藏后自动下载」。 */
        AUTO_AFTER_BOOKMARK("auto_after_bookmark"),
    }

    enum class LoginMethod(val wire: String) {
        /** 浏览器 OAuth（回调落在 OutWakeActivity，登录 / 注册两个入口共用这条回调）。 */
        OAUTH("oauth"),
        /** 浏览器 OAuth 的注册入口；只出现在 login_begin 上，回调分不出是哪个入口发起的。 */
        SIGNUP("signup"),
        REFRESH_TOKEN("refresh_token"),
        /** 从剪贴板导入账号 JSON。 */
        IMPORT("import"),
    }

    enum class LogoutReason(val wire: String) {
        USER("user"),
        /** refresh_token 失效被踢下线（TokenInterceptor）。 */
        TOKEN_INVALID("token_invalid"),
    }

    enum class SearchType(val wire: String) {
        ILLUST("illust"),
        NOVEL("novel"),
        USER("user"),
    }

    enum class QueryKind(val wire: String) {
        KEYWORD("keyword"),
        /** 粘贴了 pixiv 链接，直接跳转。 */
        URL("url"),
        /** 纯数字，按作品 id / 用户 id 直达。 */
        NUMERIC_ID("numeric_id"),
    }

    enum class SearchTrigger(val wire: String) {
        /** 带着关键词进搜索页（点标签、热门标签、发现页、深链…），搜索是导航的结果。 */
        NAVIGATION("navigation"),
        /** 在搜索页里自己发起：输入回车、点补全、改 chip、换筛选。 */
        IN_PAGE("in_page"),
    }

    enum class UserTier(val wire: String) {
        GUEST("guest"),
        FREE("free"),
        PRO("pro"),
        MAX("max"),
    }

    enum class RankGateTrigger(val wire: String) {
        PAGINATION("pagination"),
        PICKER("picker"),
        TOPIC_ACTION("topic_action"),
    }

    enum class RankGateBlockMethod(val wire: String) {
        CARD("card"),
        CTA("cta"),
        PICKER("picker"),
        TOPIC_AUTHORS("topic_authors"),
        TOPIC_UPDATES("topic_updates"),
    }

    enum class RankUpgradeCtaAction(val wire: String) {
        CHECKOUT("checkout"),
        REFERRAL("referral"),
    }

    enum class RankUpgradeDismissReason(val wire: String) {
        CLOSE_BUTTON("close_button"),
        OUTSIDE_OR_BACK("outside_or_back"),
        CHECKOUT("checkout"),
        REFERRAL("referral"),
        UNLOCKED("unlocked"),
    }

    enum class RankUnlockMethod(val wire: String) {
        ENTITLEMENT("entitlement"),
        GATE_DISABLED("gate_disabled"),
    }

    enum class RankServerDenyResult(val wire: String) {
        PLAN_REQUIRED("plan_required"),
        UPGRADE_REQUIRED("upgrade_required"),
        PREVIEW_DOWNGRADE("preview_downgrade"),
        RENEWED_OK("renewed_ok"),
    }

    enum class SubscriptionEntry(val wire: String) {
        RANK_GATE("rank_gate"),
        USAGE_PAGE("usage_page"),
        QUOTA_NOTICE("quota_notice"),
        TRANSLATE_QUOTA("translate_quota"),
        REFERRAL_PAGE("referral_page"),
    }

    enum class CheckoutAction(val wire: String) {
        SUBSCRIBE("subscribe"),
        UPGRADE("upgrade"),
        RENEW("renew"),
    }

    enum class CheckoutOutcome(val wire: String) {
        OPENED("opened"),
        BROWSER_UNAVAILABLE("browser_unavailable"),
        UNAVAILABLE("unavailable"),
        FAILED("failed"),
    }

    enum class FulfilmentOutcome(val wire: String) {
        ARRIVED("arrived"),
        TIMEOUT("timeout"),
    }

    enum class ClaimOutcome(val wire: String) {
        SUCCESS("success"),
        NOT_FOUND("not_found"),
        NOT_PAID("not_paid"),
        NOT_A_PLAN("not_a_plan"),
        TAKEN("taken"),
        REFUSED("refused"),
        BAD_NUMBER("bad_number"),
        RETRY("retry"),
        LOGIN_REQUIRED("login_required"),
    }

    enum class CorpusScope(val wire: String) {
        EXPLORE("explore"),
        CHANNELS("channels"),
        TAGS("tags"),
        STATS("stats"),
        WORKS("works"),
        ARTISTS("artists"),
        CORPUS("corpus"),
        TAG_DETAIL("tag_detail"),
        ARTIST_WORKS("artist_works"),
        TOPIC_UPDATES("topic_updates"),
        TOPIC_AUTHORS("topic_authors"),
    }

    enum class CorpusEntry(val wire: String) {
        DISCOVER_RANK("discover_rank"),
        DISCOVER_TOPIC_RAIL("discover_topic_rail"),
        SEARCH_HOME_CARD("search_home_card"),
        SEARCH_HOME_SEARCH_CTA("search_home_search_cta"),
        SEARCH_HOME_HUB_CTA("search_home_hub_cta"),
        SEARCH_HOME_PINNED_TOPIC("search_home_pinned_topic"),
        SEARCH_HOME_RECENT_TOPIC("search_home_recent_topic"),
        SEARCH_USER_ALIAS("search_user_alias"),
        HUB_HERO_SEARCH("hub_hero_search"),
        HUB_TOOLBAR_SEARCH("hub_toolbar_search"),
        HUB_STATS_SEARCH("hub_stats_search"),
        RANK_TOOLBAR_SEARCH("rank_toolbar_search"),
        USER_PROFILE_MENU("user_profile_menu"),
        TAG_LONG_PRESS("tag_long_press"),
        ARTIST_CARD_MENU("artist_card_menu"),
        TAG_DETAIL_AUTHOR("tag_detail_author"),
        ARTIST_WORKS_SEARCH("artist_works_search"),
        TAGS_TAB_CARD("tags_tab_card"),
        TAG_RANK_CARD("tag_rank_card"),
    }

    enum class CorpusTabTrigger(val wire: String) {
        INITIAL("initial"),
        SELECT("select"),
        HERO_PULSE("hero_pulse"),
        RESELECT("reselect"),
    }

    enum class CorpusFilterKey(val wire: String) {
        KIND("kind"),
        SORT("sort"),
        MIN_BOOKMARKS("min_bookmarks"),
        EXCLUDE_AI("exclude_ai"),
        WORK_TYPE("work_type"),
        RESTRICT("restrict"),
        AI("ai"),
        LENGTH("length"),
        TAG("tag"),
        TIME("time"),
        ARTIST_SORT("artist_sort"),
        CORPUS_MODE("corpus_mode"),
        ADVANCED_SHEET("advanced_sheet"),
        STATS_WINDOW("stats_window"),
        RESET("reset"),
    }

    enum class CorpusFilterValue(val wire: String) {
        ILLUST("illust"),
        MANGA("manga"),
        NOVEL("novel"),
        ROAM("roam"),
        POPULAR("popular"),
        NEW("new"),
        SHELF("shelf"),
        BM_ANY("bm_any"),
        BM_1K("bm_1k"),
        BM_5K("bm_5k"),
        BM_10K("bm_10k"),
        BM_30K("bm_30k"),
        ON("on"),
        OFF("off"),
        ALL("all"),
        EXCLUDE("exclude"),
        ONLY("only"),
        SHORT("short"),
        MEDIUM("medium"),
        LONG("long"),
        SFW("sfw"),
        R18("r18"),
        ANY("any"),
        MONTH("month"),
        YEAR("year"),
        SET("set"),
        CLEAR("clear"),
        TOTAL("total"),
        AVG("avg"),
        KEYWORD("keyword"),
        TAG("tag"),
        DAY("day"),
        WEEK("week"),
        OPEN("open"),
        APPLY("apply"),
        RESET("reset"),
    }

    enum class CorpusFilterMethod(val wire: String) {
        CONTROL("control"),
        MENU("menu"),
        CHIP_REMOVE("chip_remove"),
        SHEET("sheet"),
        EMPTY_STATE("empty_state"),
    }

    enum class CorpusSearchTrigger(val wire: String) {
        SUBMIT_BUTTON("submit_button"),
        IME_ACTION("ime_action"),
        QUICK_SUGGESTION("quick_suggestion"),
        NAVIGATION("navigation"),
        SCOPE_SWITCH("scope_switch"),
    }

    enum class CorpusSearchOutcome(val wire: String) {
        SUBMITTED("submitted"),
        EMPTY("empty"),
        TOO_LONG("too_long"),
        INVALID_CHARS("invalid_chars"),
        WITHHELD("withheld"),
    }

    enum class CorpusSearchSubmode(val wire: String) {
        ILLUST("illust"),
        MANGA("manga"),
        NOVEL("novel"),
        TOTAL("total"),
        AVG("avg"),
        KEYWORD("keyword"),
        TAG("tag"),
        TAGS_CATALOG("tags_catalog"),
        TOPIC_UPDATES("topic_updates"),
        TOPIC_AUTHORS("topic_authors"),
    }

    enum class CorpusFeedResult(val wire: String) {
        OK("ok"),
        PREVIEW("preview"),
        INCOMPLETE("incomplete"),
        EMPTY("empty"),
        LOCKED("locked"),
    }

    enum class CorpusChannelAction(val wire: String) {
        OPEN_CUSTOM("open_custom"),
        OPEN_SMART("open_smart"),
        EDITOR_OPEN("editor_open"),
        CREATE("create"),
        UPDATE("update"),
        ADD_TAG("add_tag"),
        RENAME("rename"),
        DELETE("delete"),
        UNDO_DELETE("undo_delete"),
        EDITOR_PICK_SUGGESTION("editor_pick_suggestion"),
        EDITOR_VALIDATION_FAIL("editor_validation_fail"),
    }

    enum class CorpusChannelEntry(val wire: String) {
        CHANNELS_FAB("channels_fab"),
        CHANNELS_EMPTY("channels_empty"),
        CHANNEL_MENU("channel_menu"),
        STATS_TAB("stats_tab"),
        TAG_MENU("tag_menu"),
        TAG_DETAIL("tag_detail"),
        TOPIC_UPDATES("topic_updates"),
    }

    enum class CorpusChannelMethod(val wire: String) {
        CREATE("create"),
        EDIT("edit"),
        EXCLUDE_AI("exclude_ai"),
        INCLUDE_AI("include_ai"),
        PINNED("pinned"),
        RECENT_SEARCH("recent_search"),
        PROFILE("profile"),
    }

    enum class CorpusChannelValidationError(val wire: String) {
        LIMIT("limit"),
        INVALID("invalid"),
        WITHHELD("withheld"),
        DUPLICATE("duplicate"),
        MUTED("muted"),
        EMPTY_TAGS("empty_tags"),
    }

    enum class CorpusTagAction(val wire: String) {
        LOCAL_FILTER("local_filter"),
        OPEN_DETAIL("open_detail"),
        MENU_AUTHORS("menu_authors"),
        MENU_ADD_CHANNEL("menu_add_channel"),
        MENU_COPY("menu_copy"),
        PIXIV_SEARCH("pixiv_search"),
        SAVE_CHANNEL("save_channel"),
        COPY_TAG("copy_tag"),
        SEE_ALL_AUTHORS("see_all_authors"),
        AUTHOR_PROFILE("author_profile"),
        AUTHOR_WORKS("author_works"),
    }

    enum class CorpusArtistAction(val wire: String) {
        OPEN_PROFILE("open_profile"),
        SEARCH_WORKS("search_works"),
        CARD_MENU_WORKS("card_menu_works"),
        CARD_MENU_PROFILE("card_menu_profile"),
        OPEN_TAG_SEARCH("open_tag_search"),
    }

    enum class CorpusFeedAction(val wire: String) {
        CONTINUE_PAGING("continue_paging"),
        PARTIAL_REFRESH("partial_refresh"),
        SAVE_TOPIC_CHANNEL("save_topic_channel"),
        TOPIC_OPEN_AUTHORS("topic_open_authors"),
        CLEAR_SEARCH("clear_search"),
        STATS_RETRY("stats_retry"),
        STATS_LOAD_FAIL("stats_load_fail"),
        FILTER_BUCKETS_RETRY("filter_buckets_retry"),
        FILTER_BUCKETS_FAIL("filter_buckets_fail"),
    }

    enum class CorpusInteractionMethod(val wire: String) {
        CARD("card"),
        MENU("menu"),
        LONG_CLICK("long_click"),
        HERO("hero"),
        HERO_PILL("hero_pill"),
        AVATAR("avatar"),
        TOOLBAR("toolbar"),
        EMPTY_STATE("empty_state"),
        BANNER("banner"),
        FOOTER("footer"),
        MONTH("month"),
        YEAR("year"),
        ILLUST("illust"),
        NOVEL("novel"),
    }

    /** [attach] 之后才有。 */
    @Volatile
    private var firebase: FirebaseAnalytics? = null

    /** SDK 取不到（[attach] 失败），之后的事件一律丢弃。 */
    @Volatile
    private var unavailable = false
    private val installed = AtomicBoolean(false)

    /** [attach] 之前记下的事件（冷启动首屏的 screen_view 就在这里等），读写都要持锁。 */
    private val pending = ArrayList<Pair<String, Bundle>>()
    private val screens = ScreenTracker(this)
    private val budgets = ConcurrentHashMap<String, AtomicInteger>()

    /** 已经记过的加载失败。同一个异常对象在错误态反复渲染时会被映射很多次，只记第一次。 */
    private val seenLoadErrors: MutableSet<Throwable> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

    // ── 装配 ──────────────────────────────────────────────────────────────────

    /**
     * 必须在第一个 Activity resume 之前调用（[Shaft.onCreate] 同步段）：页面浏览改成了手动上报
     * （manifest 里关掉了 SDK 的自动 screen_view），晚注册就丢掉冷启动的首屏。
     *
     * 只挂一个 lifecycle callback，**不碰 SDK**：FirebaseAnalytics 的初始化是 0d65cf7b3 实测后
     * 特意挪出首帧的那一批之一，取实例放在 [attach]。幂等。
     */
    fun install() {
        if (!installed.compareAndSet(false, true)) return
        (app as Application).registerActivityLifecycleCallbacks(screens)
    }

    /**
     * 延迟批里调（[Shaft] 的 runDeferredInit，排在 setAnalyticsCollectionEnabled 之后）：取 SDK
     * 实例，按原顺序补发此前攒下的事件，再同步用户属性。幂等。
     *
     * 补发的事件时间戳是补发那一刻（SDK 不收自定义时间），离真实时间差首帧到空闲的那一小段。
     */
    fun attach() {
        if (firebase != null || unavailable) return
        val instance = try {
            FirebaseAnalytics.getInstance(app)
        } catch (t: Throwable) {
            Timber.tag(TAG).w(t, "FirebaseAnalytics unavailable, analytics disabled")
            synchronized(pending) {
                unavailable = true
                pending.clear()
            }
            return
        }
        // 补发和置位在同一把锁里：别的线程此刻要记的事件会等补发完，再直接发，顺序不乱。
        synchronized(pending) {
            pending.forEach { (event, params) -> send(instance, event, params) }
            pending.clear()
            firebase = instance
        }
        syncUserProperties()
    }

    /**
     * 同步用户属性（要读设置、会话和 MMKV 里的语言，首帧用不到），由 [attach] 调一次。
     * 主题 / 详情页样式这类设置改了要到下次冷启动才更新，对按人群切分足够了。
     */
    private fun syncUserProperties() {
        val settings = Shaft.sSettings ?: return
        setUserProperty(UserProp.APP_CHANNEL, BuildConfig.UPDATE_CHANNEL)
        setUserProperty(
            UserProp.THEME_MODE,
            when (settings.themeType) {
                ThemeHelper.ThemeType.LIGHT_MODE -> "light"
                ThemeHelper.ThemeType.DARK_MODE -> "dark"
                else -> "system"
            },
        )
        setUserProperty(UserProp.DETAIL_UI, if (settings.isUseArtworkV3) "v3" else "classic")
        setUserProperty(UserProp.APP_LOCALE, runCatching { AppLocales.savedTag() }.getOrNull() ?: "system")
        val syncMembershipTier: (Nana7miPlan?) -> Unit = { plan ->
            val tier = if (BuildConfig.IS_LITE) MembershipTier.FREE else plan.effectiveOwnedTier()
            setUserProperty(UserProp.MEMBERSHIP_TIER, tier.planKey)
        }
        val config = remoteAppConfig?.get()
        if (config != null) {
            syncMembershipTier(config.nana7miPlan)
            config.addPlanListener { plan, _ -> syncMembershipTier(plan) }
        }
        // 登录 / 切号 / 退登都会推一次；premium 要等账号数据回来才知道，未知时清掉而不是猜。
        SessionManager.loggedInAccount.observeForever { account ->
            setUserProperty(UserProp.LOGIN_STATE, if (account?.access_token != null) "logged_in" else "guest")
            setUserProperty(UserProp.PIXIV_PREMIUM, account?.user?.is_premium?.toString())
            if (config != null) {
                syncMembershipTier(if (account?.access_token != null) config.nana7miPlan else null)
            }
        }
    }

    // ── 页面 ──────────────────────────────────────────────────────────────────

    /**
     * 当前浏览页，入队类动作在点击那一刻取它写进 payload（见 [bookmarkConfirmed]）。
     * 主线程以外也能读。
     */
    val currentSurface: String?
        get() = screens.surface

    /**
     * 承载多个逻辑页面的 Activity（首页底栏切 tab 等）在页面变了之后调用，见 [AnalyticsScreen]。
     * Activity 不在前台时什么也不做，等它 resume 时自然会记。
     */
    fun screenChanged(activity: Activity) {
        screens.onScreenChanged(activity)
    }

    internal fun logScreenView(screenName: String, screenClass: String, cameFrom: String?) {
        // Crashlytics 的自定义键只随崩溃报告上传：崩在哪一页是排查最先要的线索。
        runCatching { FirebaseCrashlytics.getInstance().setCustomKey("screen", screenName) }
        if (!isEnabled()) return
        dispatch(FirebaseAnalytics.Event.SCREEN_VIEW, Bundle(3).apply {
            putString(FirebaseAnalytics.Param.SCREEN_NAME, screenName)
            putString(FirebaseAnalytics.Param.SCREEN_CLASS, screenClass)
            if (cameFrom != null) putString(Param.SURFACE, cameFrom)
        })
    }

    // ── 内容消费 ──────────────────────────────────────────────────────────────

    /**
     * 插画详情翻到了一幅作品。
     *
     * @param illustType pixiv 的 `Illust.type`。
     * @param swipe false = 从列表点进来的第一幅，true = 在详情里左右滑到的；两者之比就是详情页的连刷深度。
     */
    fun illustView(illustType: String?, swipe: Boolean) {
        log(Event.ILLUST_VIEW) {
            putString(Param.CONTENT_TYPE, AnalyticsClassifiers.contentTypeOf(illustType).wire)
            putString(Param.NAV, if (swipe) "swipe" else "open")
        }
    }

    // ── 收藏 / 关注（PixivActionQueue 在服务端确认后调）────────────────────────

    /**
     * @param surface 入队时的 [currentSurface]，随 payload 持久化；老版本入队的行为 null，就不带。
     * @param method  入队时的 [BookmarkMethod.wire]，同上。
     */
    fun bookmarkConfirmed(
        contentType: ContentType,
        add: Boolean,
        restrict: String?,
        method: String?,
        surface: String?,
    ) {
        log(Event.BOOKMARK, surface) {
            putString(Param.CONTENT_TYPE, contentType.wire)
            putString(Param.ACTION, if (add) "add" else "remove")
            if (add) putString(Param.VISIBILITY, visibilityOf(restrict))
            if (method != null) putString(Param.METHOD, method)
        }
    }

    /**
     * 参数口径同 [bookmarkConfirmed]。公开 / 悄悄关注之间的切换不是新关注，和 EventReporter
     * 一样不记。
     */
    fun followConfirmed(follow: Boolean, restrict: String?, method: String?, surface: String?) {
        log(Event.FOLLOW, surface) {
            putString(Param.ACTION, if (follow) "add" else "remove")
            if (follow) putString(Param.VISIBILITY, visibilityOf(restrict))
            if (method != null) putString(Param.METHOD, method)
        }
    }

    /**
     * 收藏 / 关注在队列里打满重试后终态失败、界面被回滚（被用户新一次点击覆盖的不算）。
     * [Event.BOOKMARK] / [Event.FOLLOW] 已经是净成功量，这条单看失败面。
     * 进程级配额 [ACTION_FAIL_BUDGET]：一次批量收藏能有几千项，碰上限流打满重试会连着失败一大串。
     */
    fun actionFailed(actionType: String, cause: Throwable?, surface: String?) {
        if (!budget(Event.ACTION_FAIL, ACTION_FAIL_BUDGET)) return
        log(Event.ACTION_FAIL, surface) {
            putString(Param.ACTION_TYPE, actionType)
            putString(Param.REASON, cause?.let(AnalyticsClassifiers::failureType) ?: AnalyticsClassifiers.UNEXPECTED)
        }
    }

    // ── 下载 ──────────────────────────────────────────────────────────────────
    //
    // 下载记的是**请求**：它没有「服务端真值」可等，用户点了就是一次产品行为。结果面只看失败
    // （download_fail，按页记）；成功量 ≈ 请求页数 − 失败页数。不按页记成功：一次作者全部作品
    // 的批量下载能有上万页，逐页报会让这一个人的数据淹掉所有人。

    /** 插画 / 漫画 / 动图进了下载队列。[pages] 是这次入队的页数。 */
    fun illustDownload(illustType: String?, pages: Int, method: DownloadMethod) {
        download(AnalyticsClassifiers.contentTypeOf(illustType), pages, method)
    }

    fun novelDownload(novels: Int, method: DownloadMethod) {
        download(ContentType.NOVEL, novels, method)
    }

    /** 批量入队：[works] 是作品数而不是页数（页数要等消费者展开才知道）。 */
    fun bulkDownload(works: Int) {
        download(ContentType.MIXED, works, DownloadMethod.BULK)
    }

    private fun download(contentType: ContentType, count: Int, method: DownloadMethod) {
        if (count <= 0) return
        log(Event.DOWNLOAD) {
            putString(Param.CONTENT_TYPE, contentType.wire)
            putString(Param.METHOD, method.wire)
            putLong(Param.ITEM_COUNT, count.toLong())
        }
    }

    /** 插画单页下载失败（网络 / HTTP / 存储）。进程级配额 [DOWNLOAD_FAIL_BUDGET]。 */
    fun illustDownloadFailed(error: Throwable?) {
        downloadFailed(ContentType.ILLUST, AnalyticsClassifiers.downloadFailureReason(error))
    }

    /** 存储层（MediaStore / SAF）建不出目标文件，还没开始传。 */
    fun illustDownloadStorageFailed() {
        downloadFailed(ContentType.ILLUST, AnalyticsClassifiers.STORAGE_UNAVAILABLE)
    }

    /** 小说下载队列里一篇终态失败。 */
    fun novelDownloadFailed(cause: Throwable?) {
        downloadFailed(ContentType.NOVEL, cause?.let(AnalyticsClassifiers::downloadFailureReason) ?: AnalyticsClassifiers.UNEXPECTED)
    }

    private fun downloadFailed(contentType: ContentType, reason: String) {
        if (!budget(Event.DOWNLOAD_FAIL, DOWNLOAD_FAIL_BUDGET)) return
        log(Event.DOWNLOAD_FAIL) {
            // 插画管线拿不到作品类型（失败回调只有 DownloadItem），漫画 / 动图也归在 illust。
            putString(Param.CONTENT_TYPE, contentType.wire)
            putString(Param.REASON, reason)
        }
    }

    // ── 搜索 ──────────────────────────────────────────────────────────────────

    /**
     * 发起了一次搜索。**不带搜索词**（见类注释），只记它的形状。
     *
     * @param termCount 关键词按空白拆开后的个数（chip 数），反映是单标签浏览还是组合筛选。
     */
    fun search(type: SearchType, kind: QueryKind, trigger: SearchTrigger, termCount: Int) {
        log(Event.SEARCH) {
            putString(Param.SEARCH_TYPE, type.wire)
            putString(Param.QUERY_KIND, kind.wire)
            putString(Param.TRIGGER, trigger.wire)
            putLong(Param.TERM_COUNT, termCount.toLong())
        }
    }

    // ── 账号 ──────────────────────────────────────────────────────────────────

    fun loginBegin(method: LoginMethod) {
        log(Event.LOGIN_BEGIN) { putString(Param.METHOD, method.wire) }
    }

    fun login(method: LoginMethod) {
        log(Event.LOGIN) { putString(Param.METHOD, method.wire) }
    }

    fun loginFailed(method: LoginMethod, failure: PixivOAuthResult.Failure) {
        loginFailed(method, AnalyticsClassifiers.loginFailureReason(failure))
    }

    /** 换 token 的调用本身抛了（不是 [PixivOAuthResult.Failure] 那种有结论的失败）。 */
    fun loginError(method: LoginMethod, error: Throwable) {
        loginFailed(method, AnalyticsClassifiers.failureType(error))
    }

    /** 拿到了账号数据但解析不出 / 落不了库。 */
    fun loginPersistFailed(method: LoginMethod) {
        loginFailed(method, "persist_failed")
    }

    private fun loginFailed(method: LoginMethod, reason: String) {
        log(Event.LOGIN_FAIL) {
            putString(Param.METHOD, method.wire)
            putString(Param.REASON, reason)
        }
    }

    /**
     * 退出登录。被踢下线（[LogoutReason.TOKEN_INVALID]）每个进程只记一次：失效时并发中的
     * 每个请求都会各自走一遍踢人逻辑。
     */
    fun logout(reason: LogoutReason) {
        if (reason == LogoutReason.TOKEN_INVALID && !budget(LOGOUT_TOKEN_INVALID_KEY, 1)) return
        log(Event.LOGOUT) { putString(Param.REASON, reason.wire) }
    }

    // ── 错误 ──────────────────────────────────────────────────────────────────

    /**
     * 列表加载失败、错误文案展示给了用户（整屏错误态或刷新失败的轻提示）。所在页面由 GA4
     * 自动挂在事件上，不用另带。同一个异常对象只记一次，进程级配额 [LOAD_ERROR_BUDGET]。
     */
    fun loadError(error: Throwable) {
        if (!seenLoadErrors.add(error)) return
        if (!budget(Event.LOAD_ERROR, LOAD_ERROR_BUDGET)) return
        log(Event.LOAD_ERROR) { putString(Param.REASON, AnalyticsClassifiers.failureType(error)) }
    }

    // ── 付费榜单门控 & 订阅转化漏斗 ─────────────────────────────────────────────

    /** 发现页点击付费榜单入口（区分该用户当下是已解锁还是预览门控态）。 */
    fun rankGateEntry(
        route: TemplateRoute,
        requiredTier: MembershipTier,
        currentTier: UserTier,
        unlocked: Boolean,
    ) {
        log(Event.RANK_GATE_ENTRY) {
            putString(Param.RANK_ROUTE, route.screenName)
            putString(Param.REQUIRED_TIER, requiredTier.planKey)
            putString(Param.CURRENT_TIER, currentTier.wire)
            putString(Param.ACTION, if (unlocked) "unlocked" else "preview_gated")
        }
    }

    /** 付费榜单首屏命中预览截断态（其后仍有更多内容），作为滑到底部升级卡的漏斗分母。 */
    fun rankGatePreview(
        route: TemplateRoute,
        requiredTier: MembershipTier,
        currentTier: UserTier,
        previewCount: Int,
    ) {
        log(Event.RANK_GATE_PREVIEW) {
            putString(Param.RANK_ROUTE, route.screenName)
            putString(Param.REQUIRED_TIER, requiredTier.planKey)
            putString(Param.CURRENT_TIER, currentTier.wire)
            putLong(Param.ITEM_COUNT, previewCount.coerceAtLeast(0).toLong())
        }
    }

    /** 内联升级卡（[ceui.pixiv.ui.recommend.RankUpgradeFooterItem]）真正滚动进入可视区。 */
    fun rankGateFooterView(
        route: TemplateRoute,
        requiredTier: MembershipTier,
        currentTier: UserTier,
        previewCount: Int,
    ) {
        log(Event.RANK_GATE_FOOTER_VIEW) {
            putString(Param.RANK_ROUTE, route.screenName)
            putString(Param.REQUIRED_TIER, requiredTier.planKey)
            putString(Param.CURRENT_TIER, currentTier.wire)
            putLong(Param.ITEM_COUNT, previewCount.coerceAtLeast(0).toLong())
        }
    }

    /** 用户触发付费榜单拦截（点底栏卡/按钮、切月份/年份选择器、点专题画师/最新）。 */
    fun rankGateBlock(
        route: TemplateRoute,
        requiredTier: MembershipTier,
        currentTier: UserTier,
        trigger: RankGateTrigger,
        method: RankGateBlockMethod,
        previewCount: Int = 0,
    ) {
        log(Event.RANK_GATE_BLOCK) {
            putString(Param.RANK_ROUTE, route.screenName)
            putString(Param.REQUIRED_TIER, requiredTier.planKey)
            putString(Param.CURRENT_TIER, currentTier.wire)
            putString(Param.TRIGGER, trigger.wire)
            putString(Param.METHOD, method.wire)
            if (previewCount > 0) putLong(Param.ITEM_COUNT, previewCount.toLong())
        }
    }

    /** PRO / MAX 对比升级弹窗展示。 */
    fun rankUpgradeSheetView(
        route: TemplateRoute,
        requiredTier: MembershipTier,
        currentTier: UserTier,
        selectedTier: MembershipTier,
        trigger: RankGateTrigger,
        referralAvailable: Boolean,
        previewCount: Int,
    ) {
        log(Event.RANK_UPGRADE_SHEET_VIEW) {
            putString(Param.RANK_ROUTE, route.screenName)
            putString(Param.REQUIRED_TIER, requiredTier.planKey)
            putString(Param.CURRENT_TIER, currentTier.wire)
            putString(Param.TARGET_TIER, selectedTier.planKey)
            putString(Param.TRIGGER, trigger.wire)
            putString(Param.METHOD, if (referralAvailable) "with_referral" else "checkout_only")
            if (previewCount > 0) putLong(Param.ITEM_COUNT, previewCount.toLong())
        }
    }

    /** 用户在升级弹窗内手动切换 PRO / MAX 方案卡。 */
    fun rankUpgradeTierSelect(
        route: TemplateRoute,
        requiredTier: MembershipTier,
        currentTier: UserTier,
        selectedTier: MembershipTier,
        trigger: RankGateTrigger,
    ) {
        log(Event.RANK_UPGRADE_TIER_SELECT) {
            putString(Param.RANK_ROUTE, route.screenName)
            putString(Param.REQUIRED_TIER, requiredTier.planKey)
            putString(Param.CURRENT_TIER, currentTier.wire)
            putString(Param.TARGET_TIER, selectedTier.planKey)
            putString(Param.TRIGGER, trigger.wire)
        }
    }

    /** 用户点击升级弹窗的主操作（去开通）或次操作（推介计划免费领体验卡）。 */
    fun rankUpgradeCtaClick(
        action: RankUpgradeCtaAction,
        route: TemplateRoute,
        requiredTier: MembershipTier,
        currentTier: UserTier,
        selectedTier: MembershipTier,
        trigger: RankGateTrigger,
        durationSec: Long,
    ) {
        log(Event.RANK_UPGRADE_CTA_CLICK) {
            putString(Param.ACTION, action.wire)
            putString(Param.RANK_ROUTE, route.screenName)
            putString(Param.REQUIRED_TIER, requiredTier.planKey)
            putString(Param.CURRENT_TIER, currentTier.wire)
            putString(Param.TARGET_TIER, selectedTier.planKey)
            putString(Param.TRIGGER, trigger.wire)
            putLong(Param.DURATION_SEC, durationSec.coerceAtLeast(0L))
        }
    }

    /** 升级弹窗关闭（不含旋转屏重建），附带退出原因与停留时长。 */
    fun rankUpgradeSheetDismiss(
        route: TemplateRoute,
        requiredTier: MembershipTier,
        currentTier: UserTier,
        selectedTier: MembershipTier,
        trigger: RankGateTrigger,
        reason: RankUpgradeDismissReason,
        durationSec: Long,
    ) {
        log(Event.RANK_UPGRADE_SHEET_DISMISS) {
            putString(Param.RANK_ROUTE, route.screenName)
            putString(Param.REQUIRED_TIER, requiredTier.planKey)
            putString(Param.CURRENT_TIER, currentTier.wire)
            putString(Param.TARGET_TIER, selectedTier.planKey)
            putString(Param.TRIGGER, trigger.wire)
            putString(Param.REASON, reason.wire)
            putLong(Param.DURATION_SEC, durationSec.coerceAtLeast(0L))
        }
    }

    /** 打开借号用量 / 订阅页，含未登录（guest）被登录墙挡住的统计。 */
    fun subscriptionPageView(
        entry: SubscriptionEntry,
        rankRoute: TemplateRoute?,
        currentTier: UserTier,
        focusTier: MembershipTier?,
        loginRequired: Boolean,
    ) {
        log(Event.SUBSCRIPTION_PAGE_VIEW) {
            putString(Param.ENTRY, entry.wire)
            if (rankRoute != null) putString(Param.RANK_ROUTE, rankRoute.screenName)
            putString(Param.CURRENT_TIER, currentTier.wire)
            if (focusTier != null && focusTier != MembershipTier.FREE) {
                putString(Param.TARGET_TIER, focusTier.planKey)
            }
            putString(Param.RESULT, if (loginRequired) "login_required" else "ready")
        }
    }

    /** 在订阅页点击某一档卡片/按钮发起下单。 */
    fun checkoutStart(
        entry: SubscriptionEntry,
        rankRoute: TemplateRoute?,
        currentTier: UserTier,
        targetTier: MembershipTier,
        action: CheckoutAction,
    ) {
        log(Event.CHECKOUT_START) {
            putString(Param.ENTRY, entry.wire)
            if (rankRoute != null) putString(Param.RANK_ROUTE, rankRoute.screenName)
            putString(Param.CURRENT_TIER, currentTier.wire)
            putString(Param.TARGET_TIER, targetTier.planKey)
            putString(Param.ACTION, action.wire)
        }
    }

    /** 换取爱发电下单链接与拉起收银台（Custom Tab）的结果。 */
    fun checkoutResult(
        entry: SubscriptionEntry,
        rankRoute: TemplateRoute?,
        currentTier: UserTier,
        targetTier: MembershipTier,
        action: CheckoutAction,
        outcome: CheckoutOutcome,
        failureReason: String? = null,
    ) {
        log(Event.CHECKOUT_RESULT) {
            putString(Param.ENTRY, entry.wire)
            if (rankRoute != null) putString(Param.RANK_ROUTE, rankRoute.screenName)
            putString(Param.CURRENT_TIER, currentTier.wire)
            putString(Param.TARGET_TIER, targetTier.planKey)
            putString(Param.ACTION, action.wire)
            putString(Param.RESULT, outcome.wire)
            if (failureReason != null) putString(Param.REASON, failureReason)
        }
    }

    /** 从收银台返回后，订阅到账确认或轮询窗口超时。 */
    fun subscriptionFulfilment(
        entry: SubscriptionEntry,
        rankRoute: TemplateRoute?,
        previousTier: UserTier,
        targetTier: MembershipTier,
        outcome: FulfilmentOutcome,
        durationSec: Long,
    ) {
        log(Event.SUBSCRIPTION_FULFILMENT) {
            putString(Param.ENTRY, entry.wire)
            if (rankRoute != null) putString(Param.RANK_ROUTE, rankRoute.screenName)
            putString(Param.CURRENT_TIER, previousTier.wire)
            putString(Param.TARGET_TIER, targetTier.planKey)
            putString(Param.RESULT, outcome.wire)
            putLong(Param.DURATION_SEC, durationSec.coerceAtLeast(0L))
        }
    }

    /** 恢复购买 / 订单号自助认领：打开弹窗或提交认领的结果。 */
    fun subscriptionClaim(
        entry: SubscriptionEntry,
        rankRoute: TemplateRoute?,
        currentTier: UserTier,
        submitted: Boolean,
        outcome: ClaimOutcome? = null,
    ) {
        log(Event.SUBSCRIPTION_CLAIM) {
            putString(Param.ENTRY, entry.wire)
            if (rankRoute != null) putString(Param.RANK_ROUTE, rankRoute.screenName)
            putString(Param.CURRENT_TIER, currentTier.wire)
            putString(Param.ACTION, if (submitted) "submit" else "open")
            if (outcome != null) putString(Param.RESULT, outcome.wire)
        }
    }

    /** 推介计划免费体验卡激活结果，保留从榜单拦截引流而来的归因。 */
    fun referralCardActivate(
        entry: SubscriptionEntry,
        rankRoute: TemplateRoute?,
        targetTier: MembershipTier,
        succeeded: Boolean,
        failureReason: String? = null,
    ) {
        log(Event.REFERRAL_CARD_ACTIVATE) {
            putString(Param.ENTRY, entry.wire)
            if (rankRoute != null) putString(Param.RANK_ROUTE, rankRoute.screenName)
            putString(Param.TARGET_TIER, targetTier.planKey)
            putString(Param.RESULT, if (succeeded) "success" else "failed")
            if (!succeeded && failureReason != null) putString(Param.REASON, failureReason)
        }
    }

    /** 原本受门控的榜单页在当前会话内原地解锁（购卡到账、体验卡激活或远端关停门控）。 */
    fun rankGateUnlocked(
        route: TemplateRoute,
        requiredTier: MembershipTier,
        currentTier: UserTier,
        method: RankUnlockMethod,
    ) {
        log(Event.RANK_GATE_UNLOCKED) {
            putString(Param.RANK_ROUTE, route.screenName)
            putString(Param.REQUIRED_TIER, requiredTier.planKey)
            putString(Param.CURRENT_TIER, currentTier.wire)
            putString(Param.METHOD, method.wire)
        }
    }

    /** 服务端榜单鉴权拦截或票据重试结论（进程级配额 [RANK_SERVER_DENY_BUDGET]）。 */
    fun rankGateServerEvent(
        route: TemplateRoute,
        requiredTier: MembershipTier,
        currentTier: UserTier,
        result: RankServerDenyResult,
        hadTicket: Boolean,
    ) {
        if (!budget(Event.RANK_GATE_SERVER_DENY, RANK_SERVER_DENY_BUDGET)) return
        log(Event.RANK_GATE_SERVER_DENY) {
            putString(Param.RANK_ROUTE, route.screenName)
            putString(Param.REQUIRED_TIER, requiredTier.planKey)
            putString(Param.CURRENT_TIER, currentTier.wire)
            putString(Param.RESULT, result.wire)
            putString(Param.METHOD, if (hadTicket) "with_ticket" else "no_ticket")
        }
    }

    // ── Shaft 珍藏库 / 极速搜 / 兴趣频道 ─────────────────────────────────────────

    /** 用户从全站任意流量入口跳转进入珍藏体系。 */
    fun corpusEntry(
        entry: CorpusEntry,
        scope: CorpusScope,
        currentTier: UserTier,
    ) {
        log(Event.CORPUS_ENTRY) {
            putString(Param.ENTRY, entry.wire)
            putString(Param.CORPUS_SCOPE, scope.wire)
            putString(Param.CURRENT_TIER, currentTier.wire)
        }
    }

    /** 珍藏库 Hub 4 工作区或极速搜 3 搜索范围的着陆、切换与回顶。 */
    fun corpusTabSelect(
        scope: CorpusScope,
        trigger: CorpusTabTrigger,
        currentTier: UserTier,
    ) {
        log(Event.CORPUS_TAB_SELECT) {
            putString(Param.CORPUS_SCOPE, scope.wire)
            putString(Param.TRIGGER, trigger.wire)
            putString(Param.CURRENT_TIER, currentTier.wire)
        }
    }

    /** 珍藏页内实际生效的筛选、排序、统计窗口切换或重置（门控回弹不记）。 */
    fun corpusFilter(
        scope: CorpusScope,
        key: CorpusFilterKey,
        value: CorpusFilterValue,
        currentTier: UserTier,
        method: CorpusFilterMethod? = null,
        itemCount: Int? = null,
    ) {
        log(Event.CORPUS_FILTER) {
            putString(Param.CORPUS_SCOPE, scope.wire)
            putString(Param.FILTER_KEY, key.wire)
            putString(Param.FILTER_VALUE, value.wire)
            putString(Param.CURRENT_TIER, currentTier.wire)
            if (method != null) putString(Param.METHOD, method.wire)
            if (itemCount != null) putLong(Param.ITEM_COUNT, itemCount.coerceAtLeast(0).toLong())
        }
    }

    /** 珍藏极速搜提交查询、切 Scope 重搜或前置校验拦截（严禁上报搜索词原文）。 */
    fun corpusSearch(
        scope: CorpusScope,
        trigger: CorpusSearchTrigger,
        outcome: CorpusSearchOutcome,
        currentTier: UserTier,
        submode: CorpusSearchSubmode? = null,
        termCount: Int? = null,
    ) {
        log(Event.CORPUS_SEARCH) {
            putString(Param.CORPUS_SCOPE, scope.wire)
            putString(Param.TRIGGER, trigger.wire)
            putString(Param.RESULT, outcome.wire)
            putString(Param.CURRENT_TIER, currentTier.wire)
            if (submode != null) putString(Param.METHOD, submode.wire)
            if (termCount != null && termCount > 0) putLong(Param.TERM_COUNT, termCount.toLong())
        }
    }

    /** 珍藏各数据流每次新查询首屏落定后的结果质量（去重：每次首屏只记一次）。 */
    fun corpusFeedResult(
        scope: CorpusScope,
        result: CorpusFeedResult,
        submode: CorpusSearchSubmode,
        itemCount: Int,
        currentTier: UserTier,
    ) {
        log(Event.CORPUS_FEED_RESULT) {
            putString(Param.CORPUS_SCOPE, scope.wire)
            putString(Param.RESULT, result.wire)
            putString(Param.METHOD, submode.wire)
            putLong(Param.ITEM_COUNT, itemCount.coerceAtLeast(0).toLong())
            putString(Param.CURRENT_TIER, currentTier.wire)
        }
    }

    /** 自定义兴趣频道与智能频道全生命周期事件（严禁上报频道名或标签原文）。 */
    fun corpusChannel(
        action: CorpusChannelAction,
        currentTier: UserTier,
        entry: CorpusChannelEntry? = null,
        method: CorpusChannelMethod? = null,
        itemCount: Int? = null,
        validationError: CorpusChannelValidationError? = null,
    ) {
        log(Event.CORPUS_CHANNEL) {
            putString(Param.ACTION, action.wire)
            putString(Param.CURRENT_TIER, currentTier.wire)
            if (entry != null) putString(Param.ENTRY, entry.wire)
            if (method != null) putString(Param.METHOD, method.wire)
            if (itemCount != null) putLong(Param.ITEM_COUNT, itemCount.coerceAtLeast(0).toLong())
            if (validationError != null) putString(Param.REASON, validationError.wire)
        }
    }

    /** 标签墙与标签详情页互动事件（本地过滤不传原文，只记命中条数）。 */
    fun corpusTagAction(
        scope: CorpusScope,
        action: CorpusTagAction,
        currentTier: UserTier,
        method: CorpusInteractionMethod? = null,
        itemCount: Int? = null,
    ) {
        log(Event.CORPUS_TAG_ACTION) {
            putString(Param.CORPUS_SCOPE, scope.wire)
            putString(Param.ACTION, action.wire)
            putString(Param.CURRENT_TIER, currentTier.wire)
            if (method != null) putString(Param.METHOD, method.wire)
            if (itemCount != null) putLong(Param.ITEM_COUNT, itemCount.coerceAtLeast(0).toLong())
        }
    }

    /** 画师收录页、画师搜索及题材画师页的互动事件。 */
    fun corpusArtistAction(
        scope: CorpusScope,
        action: CorpusArtistAction,
        method: CorpusInteractionMethod,
        currentTier: UserTier,
    ) {
        log(Event.CORPUS_ARTIST_ACTION) {
            putString(Param.CORPUS_SCOPE, scope.wire)
            putString(Param.ACTION, action.wire)
            putString(Param.METHOD, method.wire)
            putString(Param.CURRENT_TIER, currentTier.wire)
        }
    }

    /** 珍藏流续页、局部刷新、清空搜索、洞察及筛选时间桶错误/重试（失败类受配额 [CORPUS_AUX_FAIL_BUDGET] 保护）。 */
    fun corpusFeedAction(
        scope: CorpusScope,
        action: CorpusFeedAction,
        currentTier: UserTier,
        method: CorpusInteractionMethod? = null,
        itemCount: Int? = null,
        failureCause: Throwable? = null,
    ) {
        val isFailure = action == CorpusFeedAction.STATS_LOAD_FAIL || action == CorpusFeedAction.FILTER_BUCKETS_FAIL
        if (isFailure && !budget(CORPUS_AUX_FAIL_BUDGET_KEY, CORPUS_AUX_FAIL_BUDGET)) return
        log(Event.CORPUS_FEED_ACTION) {
            putString(Param.CORPUS_SCOPE, scope.wire)
            putString(Param.ACTION, action.wire)
            putString(Param.CURRENT_TIER, currentTier.wire)
            if (method != null) putString(Param.METHOD, method.wire)
            if (itemCount != null) putLong(Param.ITEM_COUNT, itemCount.coerceAtLeast(0).toLong())
            if (isFailure) {
                putString(
                    Param.REASON,
                    failureCause?.let(AnalyticsClassifiers::failureType) ?: AnalyticsClassifiers.UNEXPECTED,
                )
            }
        }
    }

    // ── 内部 ──────────────────────────────────────────────────────────────────

    private fun visibilityOf(restrict: String?): String =
        if (restrict == Params.TYPE_PRIVATE) "private" else "public"

    private fun isEnabled(): Boolean {
        if (unavailable) return false
        // sSettings 在极早期可能还没读出来：读不到时交给 SDK 自己持久化的开关去挡。
        val settings = Shaft.sSettings
        return settings == null || settings.isFirebaseEnable
    }

    /** 这个进程里 [event] 还能不能再记一条。 */
    private fun budget(event: String, max: Int): Boolean =
        budgets.getOrPut(event) { AtomicInteger() }.incrementAndGet() <= max

    /** @param surface 默认取当前浏览页；异步确认的事件传入队时的快照（可为 null = 不带）。 */
    private inline fun log(event: String, surface: String? = screens.surface, build: Bundle.() -> Unit) {
        if (!isEnabled()) return
        val params = try {
            Bundle().apply(build)
        } catch (t: Throwable) {
            Timber.tag(TAG).w(t, "build params failed for %s", event)
            return
        }
        if (surface != null) params.putString(Param.SURFACE, surface)
        dispatch(event, params)
    }

    private fun dispatch(event: String, params: Bundle) {
        testSink?.let {
            it(event, params)
            return
        }
        firebase?.let { return send(it, event, params) }
        synchronized(pending) {
            // 持锁再看一次：attach 可能刚补发完。
            firebase?.let { return send(it, event, params) }
            if (!unavailable && pending.size < PENDING_CAP) pending += event to params
        }
    }

    private fun send(instance: FirebaseAnalytics, event: String, params: Bundle) {
        try {
            instance.logEvent(event, params)
            if (BuildConfig.DEBUG) Timber.tag(TAG).d("%s %s", event, params)
        } catch (t: Throwable) {
            Timber.tag(TAG).w(t, "logEvent failed for %s", event)
        }
    }

    private fun setUserProperty(name: String, value: String?) {
        val instance = firebase ?: return
        try {
            instance.setUserProperty(name, value)
        } catch (t: Throwable) {
            Timber.tag(TAG).w(t, "setUserProperty failed for %s", name)
        }
    }

    companion object {
        private const val TAG = "Analytics"
        private const val ACTION_FAIL_BUDGET = 30
        private const val DOWNLOAD_FAIL_BUDGET = 30
        private const val LOAD_ERROR_BUDGET = 50
        private const val RANK_SERVER_DENY_BUDGET = 30
        private const val CORPUS_AUX_FAIL_BUDGET = 30
        private const val CORPUS_AUX_FAIL_BUDGET_KEY = "corpus:aux_fail"
        private const val LOGOUT_TOKEN_INVALID_KEY = "logout:token_invalid"
        /** attach 之前最多攒多少条。正常只有冷启动首屏那一两条 screen_view。 */
        private const val PENDING_CAP = 50

        /** 统一把实时登录态与订阅档位归为 4 档 [UserTier]，Java / Kotlin 调用方共用。 */
        @JvmStatic
        fun userTierOf(tier: MembershipTier, isLoggedIn: Boolean): UserTier =
            AnalyticsClassifiers.currentUserTier(tier, isLoggedIn)
    }
}
