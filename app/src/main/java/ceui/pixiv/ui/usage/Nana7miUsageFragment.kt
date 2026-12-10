package ceui.pixiv.ui.usage

import android.content.ActivityNotFoundException
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.format.DateFormat
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.browser.customtabs.CustomTabsIntent
import androidx.lifecycle.lifecycleScope
import ceui.lisa.BuildConfig
import ceui.lisa.R
import ceui.lisa.databinding.FragmentNana7miUsageBinding
import ceui.lisa.fragments.BaseFragment
import ceui.lisa.utils.Common
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.analytics.AnalyticsClassifiers
import ceui.pixiv.api.Client
import ceui.pixiv.shaftapi.CloudTranslateEngine
import ceui.pixiv.shaftapi.Nana7miCheckoutClient
import ceui.pixiv.shaftapi.Nana7miCheckoutResult
import ceui.pixiv.shaftapi.Nana7miPlan
import ceui.pixiv.shaftapi.Nana7miQuotaResult
import ceui.pixiv.shaftapi.Nana7miQuotaWindow
import ceui.pixiv.shaftapi.PLAN_MAX
import ceui.pixiv.shaftapi.PLAN_PRO
import ceui.pixiv.shaftapi.fetchNana7miQuota
import ceui.pixiv.shaftapi.fetchTranslateQuota
import ceui.pixiv.shaftapi.requestAfdianCheckout
import ceui.pixiv.config.RemoteAppConfig
import ceui.pixiv.session.SessionManager
import ceui.pixiv.widgets.applyV3RefreshTheme
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.WitRowStyle
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Date
import java.util.Locale
import javax.inject.Inject

/**
 * 借号用量页 —— 服务端两只配额桶（`src/account.js` 的 5 小时 / 每周）的只读视图。
 *
 * 版式借 Claude Code 的 usage 页：一行一只桶，标题与百分比同排，下面是重置倒计时和进度条。
 * 落到本仓库的语汇上就是 MD3-E 分段行（[WitRowStyle]）+ V3 中性文字色：整页只有百分比和
 * 进度条带颜色（[usageAccent] 的状态色），其余一律中性 —— 强调色只给这一页真正的读数。
 *
 * 三个前提，改这页时别丢：
 *  - **桶不是滑动窗口**：到 `resetsAt` 整份额度归零，所以文案是「X 后重置」，不是「X 后 +1 次」。
 *  - **倒计时按服务端时间算**：拿响应里的 `serverTime` 当基准，设备时钟不可信。
 *  - **只给百分比，不报绝对次数**：上限是服务端可调的运营参数，报出去就成了用户预期，
 *    以后调小就变成「砍额度」。用户真正要问的两件事——还能不能用、什么时候回满——
 *    百分比和重置时间都答了。
 *
 * 打开这页不会消耗任何额度：`/v1/account/nana7mi/quota` 是纯读接口，也不会开新的计时桶。
 */
@AndroidEntryPoint
class Nana7miUsageFragment : BaseFragment<FragmentNana7miUsageBinding>() {

    @Inject lateinit var remoteAppConfig: RemoteAppConfig

    @Inject lateinit var analytics: Analytics

    @Inject lateinit var entitlements: PlanEntitlements

    companion object {
        /** 可选 Intent Extra：透传给服务端购买台账的入口来源（如 `rank_gate:year_rank`）。 */
        const val EXTRA_CHECKOUT_ENTRY = "nana7mi_checkout_entry"

        /** 可选 Intent Extra：从付费榜单拦截跳转而来时，渲染后自动滚到订阅方案区。 */
        const val EXTRA_FOCUS_TIER = "nana7mi_focus_tier"

        /** 进入警戒色阶的百分比。以下是主题色，从这里开始 黄 → 橙 → 红。 */
        private const val WARN_FROM = 60

        /**
         * 这一页在下单请求里的默认署名。服务端把它连同 App 版本、机型一起记进购买台账，
         * 于是「主动翻到用量页来买」「被榜单拦截来买」和「被额度挡住才来买」在后台分得清。
         */
        private const val CHECKOUT_ENTRY = "usage_page"

        /** [onSaveInstanceState] 的键。只存「在飞的那笔单」，页面数据重建后重拉即可。 */
        private const val STATE_PENDING_SINCE = "pending_since"
        private const val STATE_PENDING_OWNED = "pending_owned"
        private const val STATE_PENDING_EXPIRES = "pending_expires"
        private const val STATE_PENDING_TARGET_PLAN = "pending_target_plan"
        private const val STATE_PENDING_PREVIOUS_TIER = "pending_previous_tier"
        private const val STATE_PAGE_VIEW_LOGGED = "page_view_logged"

        /**
         * 从收银台回来之后多久问一次服务端（见 [watchFulfilment]）。两档，不是一个定值。
         *
         * 到账几乎总是发生在头几十秒里：爱发电一推，服务端当场发货。所以前 [FULFILMENT_FAST_MS]
         * 用 5 秒盯着——这一段的响应速度就是用户对「买完自动刷新」的全部感受。
         *
         * 过了这一段还没到，就不是「马上要来了」，而是推送迟到、要等服务端那个 5 分钟的兜底
         * 轮询。这时候继续 5 秒一发只是在把一个纯读接口打成轮询：同样的等待时间，20 秒一次
         * 和 5 秒一次对用户没有可感知的差别，请求数却差四倍。
         */
        private const val FULFILMENT_POLL_FAST_MS = 5_000L
        private const val FULFILMENT_POLL_SLOW_MS = 20_000L

        /** 多久之后从快档切到慢档。 */
        private const val FULFILMENT_FAST_MS = 30_000L

        /**
         * 最多等这么久。定成 5 分半是为了**盖住服务端那个 5 分钟的兜底轮询**——推送彻底没来
         * 时，兜底轮询是发货的最后一条路，窗口比它短就等于保证等不到。
         *
         * 到点还没到账就说一句实话然后收手：这是个纯读接口上的轮询，必须有头。剩下的交给
         * 下拉刷新。
         */
        private const val FULFILMENT_WINDOW_MS = 5 * 60_000L + 30_000L

        /**
         * 在售的档位，按价格从低到高。这份表要和爱发电上真实挂着的方案对齐 —— app 这边
         * 只是把价格提前摆出来，收款和发货都以爱发电回来的订单为准，两边不一致会当场翻车。
         *
         * [Plan.bestValue] 不是随手贴的标签：20x 的单价是 ¥0.995/x，5x 是 ¥1.98/x，确实
         * 更划算。改价之后记得重算，别让这个徽章说谎。
         *
         * 卖点只说**倍率**，不说绝对次数 —— 和这页顶上那条规矩是同一条：上限是服务端可调的
         * 运营参数，写进卖点就成了承诺，以后调小就变成「砍额度」。
         */
        private val PLANS = listOf(
            Plan(
                key = PLAN_PRO,
                titleRes = R.string.nana7mi_usage_plan_5x_title,
                descRes = R.string.nana7mi_usage_plan_5x_desc,
                rankFeatureRes = R.string.nana7mi_usage_plan_feature_ranks_pro,
                monthlyYuan = 9.9,
                multiplier = 5,
                brand = PlanBrand.PRO,
            ),
            Plan(
                key = PLAN_MAX,
                titleRes = R.string.nana7mi_usage_plan_20x_title,
                descRes = R.string.nana7mi_usage_plan_20x_desc,
                rankFeatureRes = R.string.nana7mi_usage_plan_feature_ranks_max,
                monthlyYuan = 19.9,
                multiplier = 20,
                brand = PlanBrand.MAX,
                bestValue = true,
            ),
        )
    }

    private class Plan(
        /** 服务端的档位 key，用来认出「这一行就是他买的那一档」。 */
        val key: String,
        @param:StringRes @get:StringRes val titleRes: Int,
        @param:StringRes @get:StringRes val descRes: Int,
        @param:StringRes @get:StringRes val rankFeatureRes: Int,
        /** 元，可以带小数（¥9.9）。渲染走 [priceText]，别直接塞进 format。 */
        val monthlyYuan: Double,
        val multiplier: Int,
        val brand: PlanBrand,
        val bestValue: Boolean = false,
    )

    /** 仅在从付费榜单拦截页直达时自动滚动一次到方案区。 */
    private var scrolledToFocusedPlans = false

    /** 正在换下单链接的那一档。同时也是防连点：一次只允许一笔在飞。 */
    private var checkoutInFlight: String? = null

    /** initData 那次加载不算「回到这页」，见 [onResume]。 */
    private var everResumed = false

    /**
     * 刚开出去一笔单的时刻（[SystemClock.elapsedRealtime]，改系统时间不受影响）；0 = 没有在等的单。
     *
     * 发货不是同步的：爱发电把订单推回服务端才发货，这一跳通常几秒，推送迟到时要等服务端
     * 那个 5 分钟的兜底轮询。也就是说「从收银台回来那一刻」拉到的档位**大概率还是旧的**，
     * 只刷一次正好刷在空档上——这就是「买完回来页面没变」的由来。所以下过单之后改成
     * 盯着看，见 [watchFulfilment]。
     */
    private var pendingSince = 0L

    /**
     * 下单前那一刻的订阅指纹（买的哪一档 + 到期时间）。和它不一样就说明这笔单到账了。
     *
     * **null = 还没有基线**，不是「基线是空的」。下单那一刻本地可能压根还不知道档位
     * （冷启动缓存是空的、首次加载还没回来），这时候拿 null 当基线去比，服务端第一次
     * 答的 `pro` 就已经和它不同了——一个老订户点开续费页、什么都没买，回来就会被告知
     * 「订阅已到账」。所以没有基线时先拿第一次答复补上基线，从第二次起才开始比。
     */
    private var pendingPlan: Pair<String?, Long?>? = null

    /** 正在盯的那个协程。只在本页可见时跑，[onPause] 就停。 */
    private var fulfilmentWatch: Job? = null

    /** 下单归因上下文：跨重建保留，到账或超时时与起点配对上报。 */
    private var pendingTargetPlan: String? = null
    private var pendingPreviousTier: Analytics.UserTier? = null
    private var pageViewLogged: Boolean = false

    /**
     * 当前档位。先用冷启动缓存的那份（第一帧就有答案），额度接口返回后换成服务端此刻认的。
     *
     * 认的是 [Nana7miPlan.owned]（他买了什么），不是 `key`（按什么计量）—— 试运营期间
     * 服务端给所有人抬到 Max，拿 `key` 去高亮会把没付钱的人显示成 Max 订户。
     */
    private var plan: Nana7miPlan? = null

    /**
     * 「有一笔单在飞」必须活过 Activity 重建。
     *
     * TemplateActivity 没有声明 configChanges，转个屏就是一次重建；而用户跳去微信付款
     * 那几分钟里，本页被杀掉重建（转屏、深色模式、系统回收进程）一点都不稀奇。字段随之
     * 清零的话，回来时 [pendingSince] 是 0、[everResumed] 是 false，于是既不盯也不刷——
     * 正好退回成这次要修的那个 bug，而且是在它最容易发生的那条路径上。
     *
     * 存 [SystemClock.elapsedRealtime] 而不是墙钟：跨进程重建后它照样连续，重启后归零，
     * 而重启本来就该让这笔「在飞的单」作废。
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        savedInstanceState?.let { saved ->
            pageViewLogged = saved.getBoolean(STATE_PAGE_VIEW_LOGGED, false)
            // 存进来的时刻要过一遍闸：不在 [0, 窗口) 里就当没有这笔单。挡两种情况——
            // 中间重启过（elapsedRealtime 归零，差值成负数，那样的话窗口永远到不了，
            // 会一直轮询下去），以及这份 state 本身已经放了比窗口还久。
            val since = saved.getLong(STATE_PENDING_SINCE, 0L)
            val waited = SystemClock.elapsedRealtime() - since
            if (since > 0L && waited >= 0L && waited < FULFILMENT_WINDOW_MS) {
                pendingSince = since
                if (saved.containsKey(STATE_PENDING_OWNED) ||
                    saved.containsKey(STATE_PENDING_EXPIRES)
                ) {
                    pendingPlan = saved.getString(STATE_PENDING_OWNED) to
                            saved.getLong(STATE_PENDING_EXPIRES, 0L).takeIf { ms -> ms > 0L }
                }
                pendingTargetPlan = saved.getString(STATE_PENDING_TARGET_PLAN)
                pendingPreviousTier = saved.getString(STATE_PENDING_PREVIOUS_TIER)?.let { name ->
                    runCatching { Analytics.UserTier.valueOf(name) }.getOrNull()
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_PAGE_VIEW_LOGGED, pageViewLogged)
        if (pendingSince <= 0L) return
        outState.putLong(STATE_PENDING_SINCE, pendingSince)
        pendingPlan?.let { (owned, expiresAt) ->
            outState.putString(STATE_PENDING_OWNED, owned)
            outState.putLong(STATE_PENDING_EXPIRES, expiresAt ?: 0L)
        }
        pendingTargetPlan?.let { outState.putString(STATE_PENDING_TARGET_PLAN, it) }
        pendingPreviousTier?.let { outState.putString(STATE_PENDING_PREVIOUS_TIER, it.name) }
    }

    override fun initLayout() {
        mLayoutID = R.layout.fragment_nana7mi_usage
    }

    override fun bindView(root: View): FragmentNana7miUsageBinding = FragmentNana7miUsageBinding.bind(root)

    override fun initData() {
        baseBind.toolbar.setNavigationOnClickListener { mActivity.finish() }
        baseBind.errorState.setOnClickListener { load() }
        // 下拉刷新：额度和档位都是服务端此刻的读数，用户想再确认一次时得有个手动的口子，
        // 而不是只能退出去再进来。
        baseBind.swipeRefresh.applyV3RefreshTheme()
        baseBind.swipeRefresh.setOnRefreshListener { load(withSpinner = false, pulled = true) }
        val palette = V3Palette.from(mContext)
        baseBind.errorAction.setTextColor(palette.primary)
        plan = remoteAppConfig.nana7miPlan
        bindPlanLabel()
        var renderedRankGate = entitlements.isRankGateEnabled
        setupPlans(palette)
        entitlements.observeSnapshot(viewLifecycleOwner) { snapshot ->
            if (snapshot.rankGateEnabled != renderedRankGate) {
                renderedRankGate = snapshot.rankGateEnabled
                if (view != null) {
                    setupPlans(V3Palette.from(mContext))
                }
            }
        }
        // 「已在爱发电付款但没到账？」—— 站内直接下的单没有身份，只能拿订单号来认领。
        baseBind.claimEntry.setTextColor(palette.primary)
        baseBind.claimEntry.setOnClickListener {
            if (SessionManager.loggedInUid <= 0L) return@setOnClickListener
            if (childFragmentManager.isStateSaved || childFragmentManager.findFragmentByTag("nana7mi_claim") != null) {
                return@setOnClickListener
            }
            val (entry, rankRoute) = subscriptionSource()
            analytics.subscriptionClaim(
                entry = entry,
                rankRoute = rankRoute,
                currentTier = currentUserTier(),
                submitted = false,
            )
            Nana7miClaimSheet.newInstance(activity?.intent?.getStringExtra(EXTRA_CHECKOUT_ENTRY))
                .show(childFragmentManager, "nana7mi_claim")
        }
        childFragmentManager.setFragmentResultListener(
            Nana7miClaimSheet.REQUEST_KEY, viewLifecycleOwner,
        ) { _, _ ->
            // 刚认领到账：档位和两只桶的 max 都变了，就地重拉一次。
            load(withSpinner = false)
        }
        if (!pageViewLogged) {
            pageViewLogged = true
            val (entry, rankRoute) = subscriptionSource()
            val focusTier = activity?.intent?.getStringExtra(EXTRA_FOCUS_TIER)
                ?.let(MembershipTier::fromPlanKey)
                ?.takeIf { it != MembershipTier.FREE }
            analytics.subscriptionPageView(
                entry = entry,
                rankRoute = rankRoute,
                currentTier = currentUserTier(),
                focusTier = focusTier,
                loginRequired = SessionManager.loggedInUid <= 0L,
            )
        }
        load()
    }

    private fun subscriptionSource(): Pair<Analytics.SubscriptionEntry, ceui.pixiv.ui.navigation.TemplateRoute?> =
        AnalyticsClassifiers.parseSubscriptionSource(
            activity?.intent?.getStringExtra(EXTRA_CHECKOUT_ENTRY),
            Analytics.SubscriptionEntry.USAGE_PAGE,
        )

    private fun currentOwnedTier(): MembershipTier =
        plan?.effectiveOwnedTier() ?: entitlements.currentTier()

    private fun currentUserTier(): Analytics.UserTier =
        Analytics.userTierOf(currentOwnedTier(), SessionManager.loggedInUid > 0L)

    /**
     * 标题旁边的「当前方案 Max（20x）」。
     *
     * 说的是他**买的那一档**（[Nana7miPlan.ownedDisplay]）。计量档位在试运营期间会被服务端
     * 抬高，拿那个来写「当前方案」等于告诉一个没付钱的人他买了 Max。
     *
     * 拿不到就整块 gone。空着一块，比写个假的让人误判自己订阅状态强。
     */
    private fun bindPlanLabel() {
        // pixiv 官方会员尚未开通 Shaft 订阅时，顶部卡片已展示金色「pixiv 会员 · 不限」，
        // 不再在上方叠加「当前方案 Free（1x）」避免与下方「不限」观感冲突；真正拥有 Shaft PRO/MAX 后再显示。
        if (SessionManager.isPremium && plan?.isPaid != true) {
            baseBind.usagePlanLabel.visibility = View.GONE
            return
        }
        val owned = plan?.ownedDisplay
        baseBind.usagePlanLabel.apply {
            if (owned == null) {
                visibility = View.GONE
            } else {
                text = getString(R.string.nana7mi_usage_plan_label_current, owned.first, owned.second)
                visibility = View.VISIBLE
            }
        }
    }

    /**
     * 底部订阅区。按定价页排，不按设置项排 —— 版式理由写在 item_nana7mi_plan_card.xml 里。
     *
     * 这里只做运行时才能做的事：把卡片底、分隔线、按钮底从主题色派生出来，所以十档预设和
     * 自定义 HEX 都自动跟随。方案表是数据不是布局：加档、改价、改文案只动 [PLANS]。
     */
    private fun setupPlans(palette: V3Palette) {
        val host = baseBind.planRows
        host.removeAllViews()
        val inflater = LayoutInflater.from(mContext)
        PLANS.forEach { plan ->
            val card = inflater.inflate(R.layout.item_nana7mi_plan_card, host, false)
            bindPlan(card, plan, palette)
            host.addView(card)
        }
    }

    private fun bindPlan(card: View, plan: Plan, palette: V3Palette) {
        val current = this.plan?.takeIf { it.isPaid && it.owned == plan.key }
        // 他手里有一档**更高**的、还在有效期内。这一档的按钮必须停掉：服务端对「Max 用户买 Pro」
        // 的处理是把订单扣成 held 等人工（降级不自动执行，见 pixshaft-api grantNana7miPlan），
        // 也就是说他付了钱、什么都不会发生、这页会一直「等到账」。与其让他付完再等人，
        // 不如在这里就不让点。等 Max 到期，这一档自然又能选了。
        val belowOwned = this.plan
            ?.takeIf { it.isPaid }
            ?.ownedDisplay?.second
            ?.let { ownedMultiplier -> ownedMultiplier > plan.multiplier } == true
        val accent = plan.brand.text(palette.isDark)
        // 已订阅的那一档整张卡描一道实边：一屏两张卡，得让「我在这一档上」一眼看出来，
        // 而不是靠读徽章上那四个字。
        card.background = planCardBackground(plan.brand, highlighted = current != null)

        card.findViewById<TextView>(R.id.plan_title).apply {
            text = getString(plan.titleRes)
            setTextColor(accent)
        }
        card.findViewById<TextView>(R.id.plan_tier_pill).apply {
            // 直接用服务端的档位 key 大写，不进 strings：PRO / MAX 是商品名，不是要翻译的
            // 文案，而且这个词必须和服务端、后台、客服口径逐字一致——落到 7 份翻译里迟早会
            // 有一份被改成别的说法。
            text = plan.key.uppercase(Locale.ROOT)
            background = pillBackground(plan.brand)
            setTextColor(ContextCompat.getColor(mContext, R.color.always_white))
        }
        card.findViewById<TextView>(R.id.plan_desc).text = when {
            // 已经买了这一档：卖点换成他真正关心的那件事——什么时候到期。
            current != null -> expiryText(current)
            belowOwned -> getString(R.string.nana7mi_usage_plan_lower_desc)
            else -> getString(plan.descRes)
        }
        card.findViewById<TextView>(R.id.plan_price).apply {
            text = priceText(plan.monthlyYuan)
            setTextColor(accent)
        }
        // 分隔线跟着品牌色走一档很淡的，用中性发丝线会在一张有色卡片上显脏。
        card.findViewById<View>(R.id.plan_divider)
            .setBackgroundColor(withAlpha(plan.brand.tint, 0.22f))
        card.findViewById<TextView>(R.id.plan_badge).apply {
            // 「当前方案」压过「更划算」：他已经在这一档上了，再劝他划算没有意义。
            val badge = when {
                current != null -> getString(R.string.nana7mi_usage_plan_current)
                plan.bestValue -> getString(R.string.nana7mi_usage_plan_badge)
                else -> null
            }
            text = badge
            visibility = if (badge != null) View.VISIBLE else View.GONE
            if (badge != null) {
                background = GradientDrawable().apply {
                    cornerRadius = 999f * resources.displayMetrics.density
                    setColor(withAlpha(plan.brand.tint, 0.18f))
                }
                setTextColor(accent)
            }
        }
        bindFeatures(card.findViewById(R.id.plan_features), plan, accent)
        bindCta(card, plan, isCurrent = current != null, belowOwned = belowOwned)
    }

    /**
     * 价格读数。爱发电上挂的是 ¥9.9 / ¥19.9，所以这里必须能显示小数位。
     *
     * 两个刻意的地方：整数价（真出现 ¥29 这种档位时）不补 `.0`；小数点固定用 [Locale.US]
     * 格式化 —— 俄语/土耳其语环境下 `%.2f` 会出「9,9」，而用户在爱发电结账页上看到的是
     * 「9.9」，两处对不上会让人以为点错了档。货币符号在 string 资源里，不进这里。
     */
    private fun priceText(yuan: Double): String {
        val amount =
            if (yuan == Math.floor(yuan)) yuan.toLong().toString()
            else String.format(Locale.US, "%.2f", yuan).trimEnd('0').trimEnd('.')
        return getString(R.string.nana7mi_usage_plan_price, amount)
    }

    /** 同一个色相压到指定不透明度。品牌色只有四个定值，其余层次都从它们派生。 */
    @ColorInt
    private fun withAlpha(@ColorInt color: Int, fraction: Float): Int =
        ColorUtils.setAlphaComponent(color, (255 * fraction).toInt().coerceIn(0, 255))

    /**
     * 卖点清单。三条都说得起：热度排序是这东西本身，倍率同时抬两只桶（服务端两档一起乘），
     * 到期自动回免费档也是真的（服务端没有任何东西会去续期，过期的记录当场读作 Free）。
     *
     * 倍率写「5×」而不是「25 次 / 5 小时」——绝对次数是运营参数，见 [PLANS] 上的注释。
     */
    private fun bindFeatures(host: LinearLayout, plan: Plan, @ColorInt accent: Int) {
        host.removeAllViews()
        val inflater = LayoutInflater.from(mContext)
        val lines = buildList {
            add(getString(R.string.nana7mi_usage_plan_feature_sort))
            if (entitlements.isRankGateEnabled) {
                add(getString(plan.rankFeatureRes))
            }
            add(getString(R.string.nana7mi_usage_plan_feature_multiplier, plan.multiplier))
            add(getString(R.string.nana7mi_usage_plan_feature_lapse))
        }
        lines.forEach { line ->
            val row = inflater.inflate(R.layout.item_nana7mi_plan_feature, host, false)
            row.findViewById<TextView>(R.id.feature_check).setTextColor(accent)
            row.findViewById<TextView>(R.id.feature_text).text = line
            host.addView(row)
        }
    }

    /**
     * 卡片底部的整幅按钮。已订阅的那一档写「续费」——他点进来多半就是为了续，写「选择」
     * 会让人以为是要换一档。
     *
     * 整张卡也可点，和按钮同一个动作：卡片这么大，要求用户精准命中底部那一条不合理。
     */
    private fun bindCta(card: View, plan: Plan, isCurrent: Boolean, belowOwned: Boolean) {
        val cta = card.findViewById<TextView>(R.id.plan_cta)
        val busy = checkoutInFlight == plan.key
        val anyBusy = checkoutInFlight != null
        cta.text = when {
            busy -> getString(R.string.nana7mi_usage_plan_cta_loading)
            isCurrent -> getString(R.string.nana7mi_usage_plan_cta_renew)
            belowOwned -> getString(R.string.nana7mi_usage_plan_cta_included)
            else -> getString(R.string.nana7mi_usage_plan_cta_choose, getString(plan.titleRes))
        }
        cta.background = ctaBackground(plan.brand)
        cta.setTextColor(ContextCompat.getColor(mContext, R.color.always_white))
        // 有一笔在飞时整组按钮都停用：两条下单链接同时开出去，用户会在浏览器里看到两个
        // 订单页，而其中一个是他已经不想要的那一档。比他现有档位低的那档也停用（见 bindPlan）。
        val disabled = (anyBusy && !busy) || belowOwned
        cta.alpha = if (disabled) 0.4f else 1f
        val click = View.OnClickListener { startCheckout(plan) }
        val clickable = !anyBusy && !belowOwned
        cta.isEnabled = clickable
        cta.setOnClickListener(if (clickable) click else null)
        card.isEnabled = clickable
        card.setOnClickListener(if (clickable) click else null)
    }

    /**
     * 换一条带身份的下单链接，然后交给浏览器。
     *
     * **必须走服务端换链接，不能在客户端拼爱发电的 URL。** 链接里那段签名令牌是「这单是谁买的」
     * 的唯一凭据；少了它，订单回到服务端时没有身份，只能落进后台等人工认领，而用户那边是
     * 付了钱却什么都没发生。所以换链接失败时就老实报错让他重试，绝不退回去开一个裸链接。
     *
     * 用 Custom Tab 而不是内置 WebView：付款要跳微信/支付宝，那是 app intent，普通 WebView
     * 跟不过去，会停在一个永远转圈的收银台上。
     */
    private fun startCheckout(plan: Plan) {
        if (checkoutInFlight != null) return
        val uid = SessionManager.loggedInUid
        if (uid <= 0L) return
        val (entry, rankRoute) = subscriptionSource()
        val currentOwned = currentOwnedTier()
        val userTier = Analytics.userTierOf(currentOwned, isLoggedIn = true)
        val targetTier = MembershipTier.fromPlanKey(plan.key)
        val checkoutAction = AnalyticsClassifiers.checkoutActionOf(currentOwned, targetTier)
        analytics.checkoutStart(
            entry = entry,
            rankRoute = rankRoute,
            currentTier = userTier,
            targetTier = targetTier,
            action = checkoutAction,
        )
        checkoutInFlight = plan.key
        setupPlans(V3Palette.from(mContext))
        val checkoutEntry = activity?.intent
            ?.getStringExtra(EXTRA_CHECKOUT_ENTRY)
            ?.takeIf { it.isNotBlank() }
            ?: CHECKOUT_ENTRY
        viewLifecycleOwner.lifecycleScope.launch {
            val result = Client.pixshaft.requestAfdianCheckout(
                uid = uid,
                plan = plan.key,
                client = Nana7miCheckoutClient(
                    appVersion = BuildConfig.VERSION_NAME,
                    versionCode = BuildConfig.VERSION_CODE,
                    entry = checkoutEntry,
                    device = Build.MODEL,
                    locale = Locale.getDefault().toLanguageTag(),
                    android = Build.VERSION.RELEASE,
                ),
            )
            checkoutInFlight = null
            setupPlans(V3Palette.from(mContext))
            when (result) {
                is Nana7miCheckoutResult.Success -> {
                    val opened = openCheckout(result.url)
                    analytics.checkoutResult(
                        entry = entry,
                        rankRoute = rankRoute,
                        currentTier = userTier,
                        targetTier = targetTier,
                        action = checkoutAction,
                        outcome = if (opened) {
                            Analytics.CheckoutOutcome.OPENED
                        } else {
                            Analytics.CheckoutOutcome.BROWSER_UNAVAILABLE
                        },
                    )
                    if (opened) markPending(plan.key, userTier)
                }
                Nana7miCheckoutResult.Unavailable -> {
                    analytics.checkoutResult(
                        entry = entry,
                        rankRoute = rankRoute,
                        currentTier = userTier,
                        targetTier = targetTier,
                        action = checkoutAction,
                        outcome = Analytics.CheckoutOutcome.UNAVAILABLE,
                    )
                    Common.showToast(getString(R.string.nana7mi_usage_plan_unavailable))
                }
                is Nana7miCheckoutResult.Failure -> {
                    analytics.checkoutResult(
                        entry = entry,
                        rankRoute = rankRoute,
                        currentTier = userTier,
                        targetTier = targetTier,
                        action = checkoutAction,
                        outcome = Analytics.CheckoutOutcome.FAILED,
                        failureReason = AnalyticsClassifiers.checkoutFailureReason(result.httpCode, result.cause),
                    )
                    Common.showToast(getString(R.string.nana7mi_usage_plan_checkout_failed))
                }
            }
        }
    }

    /** @return 收银台真的开出去了没有 —— 没开出去就没有「在等的单」可盯。 */
    private fun openCheckout(url: String): Boolean =
        ceui.lisa.helper.WebLinkHelper.openInCustomTab(mContext, url)

    /** 记下「有一笔单在飞」和下单前的档位快照，回来之后拿它比对。 */
    private fun markPending(targetPlanKey: String, previousTier: Analytics.UserTier) {
        pendingSince = SystemClock.elapsedRealtime()
        // plan 为 null 时**不造一个假基线**（见 [pendingPlan]）：留空，让第一次答复来当基线。
        pendingPlan = plan?.let { it.owned to it.ownedExpiresAt }
        pendingTargetPlan = targetPlanKey
        pendingPreviousTier = previousTier
    }

    private fun clearPending() {
        pendingSince = 0L
        pendingPlan = null
        pendingTargetPlan = null
        pendingPreviousTier = null
    }

    /**
     * 回到这页就重新拉一次 —— 刚从收银台回来的人，进来就该看到额度已经变了。
     *
     * 跳过第一次：[initData] 刚拉过，重复一次只是白打一个请求。
     *
     * ⚠️ 刚下过单的那一次**不能只拉一次**：发货是异步的（爱发电推回服务端才发货），
     * 用户按返回键比那一跳快，只刷一次刷到的必然还是旧档位，页面于是看着像「买了没反应」。
     * 那种情况走 [watchFulfilment]。
     */
    override fun onResume() {
        super.onResume()
        // 回来这一次是**静默刷新**：不转圈、失败也不换成错误页。从收银台回来看到整页先空白
        // 再重画，读起来像页面崩了重开一次；而这时候屏幕上那份数据本来就还是对的，最多差
        // 一次刚买的档位——真刷到了就地换掉，刷不到保持原样，没有一种情况值得把它清空。
        val firstResume = !everResumed
        everResumed = true
        // 有单在飞就一律盯着，**包括重建后的第一次 resume**：那一次 initData 只拉了一发，
        // 而这笔单大概率还没到账。发货要等爱发电推回服务端，那一跳比用户按返回键慢。
        if (pendingSince > 0L) {
            watchFulfilment()
            return
        }
        if (!firstResume) load(withSpinner = false)
    }

    override fun onPause() {
        super.onPause()
        // 页面看不见了就别再轮询。[pendingSince] 留着，回来接着盯，窗口按总时长算。
        fulfilmentWatch?.cancel()
        fulfilmentWatch = null
    }

    /**
     * 下过单之后盯着服务端，直到这笔单到账（或等超时）。
     *
     * 只在本页可见时跑，[FULFILMENT_WINDOW_MS] 封顶 —— 这是一个纯读接口上的轮询，
     * 必须有头。等不到就说一句实话，剩下的交给下拉刷新。
     */
    private fun watchFulfilment() {
        if (fulfilmentWatch?.isActive == true) return
        fulfilmentWatch = viewLifecycleOwner.lifecycleScope.launch {
            while (isActive && pendingSince > 0L) {
                val uid = SessionManager.loggedInUid
                if (uid <= 0L) break
                if (fetchAndRender(uid, withSpinner = false, pulled = false)) break
                val waited = SystemClock.elapsedRealtime() - pendingSince
                if (waited >= FULFILMENT_WINDOW_MS) {
                    val (entry, rankRoute) = subscriptionSource()
                    val targetTier = MembershipTier.fromPlanKey(pendingTargetPlan)
                        .takeIf { it != MembershipTier.FREE } ?: MembershipTier.PRO
                    analytics.subscriptionFulfilment(
                        entry = entry,
                        rankRoute = rankRoute,
                        previousTier = pendingPreviousTier ?: currentUserTier(),
                        targetTier = targetTier,
                        outcome = Analytics.FulfilmentOutcome.TIMEOUT,
                        durationSec = (waited / 1000L).coerceAtLeast(0L),
                    )
                    clearPending()
                    Common.showToast(getString(R.string.nana7mi_usage_plan_still_pending))
                    break
                }
                delay(if (waited < FULFILMENT_FAST_MS) FULFILMENT_POLL_FAST_MS else FULFILMENT_POLL_SLOW_MS)
            }
        }
    }

    /**
     * 卡片底。已订阅的那一档描实边（alpha60），其余是发丝边 —— 差别要在余光里就成立，
     * 不能只靠读文字。
     */
    private fun planCardBackground(brand: PlanBrand, highlighted: Boolean): RippleDrawable {
        val density = resources.displayMetrics.density
        val radius = 20f * density
        val fill = GradientDrawable().apply {
            cornerRadius = radius
            setColor(withAlpha(brand.tint, 0.10f))
            setStroke(
                ((if (highlighted) 1.5f else 1f) * density).toInt().coerceAtLeast(1),
                withAlpha(brand.tint, if (highlighted) 0.55f else 0.26f),
            )
        }
        // mask 决定 ripple 的形状：没有它水波会漫成方角，露出圆角外面
        val mask = GradientDrawable().apply {
            cornerRadius = radius
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(withAlpha(brand.tint, 0.20f)), fill, mask)
    }

    /** 右上角档位牌的底：同按钮一样的实心品牌色，只是圆成胶囊。 */
    private fun pillBackground(brand: PlanBrand): GradientDrawable = GradientDrawable().apply {
        cornerRadius = 999f * resources.displayMetrics.density
        setColor(brand.solidFill)
    }

    /**
     * 按钮底：实心品牌深调，与纯白文字在日夜双模下满足 ≥ 4.5:1 对比度。
     */
    private fun ctaBackground(brand: PlanBrand): RippleDrawable {
        val density = resources.displayMetrics.density
        val radius = 14f * density
        val fill = GradientDrawable().apply {
            cornerRadius = radius
            setColor(brand.solidFill)
        }
        val mask = GradientDrawable().apply {
            cornerRadius = radius
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(withAlpha(brand.base, 0.22f)), fill, mask)
    }

    /**
     * 「2026/09/18 到期」。只给日期不给时分：月付订阅的到期精确到分钟对用户没有意义，
     * 反而让一行本来一眼扫过的信息变成要读的数字。
     */
    private fun expiryText(plan: Nana7miPlan): String {
        val until = plan.ownedExpiresAt
            ?: return getString(R.string.nana7mi_usage_plan_current_no_expiry)
        return getString(
            R.string.nana7mi_usage_plan_expires,
            DateFormat.getDateFormat(mContext).format(Date(until)),
        )
    }

    /**
     * @param withSpinner 首次进入（和手动重试）要有加载态；静默刷新和下拉刷新都不要——
     *   它们是在已经画好的内容上做替换，转圈和错误页都只会把用户看得好好的一屏拿走。
     * @param pulled 用户自己拽下来的。它和静默刷新的区别只在**失败时**：手动动作必须有
     *   回音，否则圈一收、什么都没变，人分不清是刷过了没变化还是根本没刷成。
     */
    private fun load(withSpinner: Boolean = true, pulled: Boolean = false) {
        val uid = SessionManager.loggedInUid
        if (uid <= 0L) {
            baseBind.swipeRefresh.isRefreshing = false
            // 未登录不是「加载失败」：没有可重试的东西，所以这一态不给重试文案。
            showError(getString(R.string.nana7mi_usage_login_required), retryable = false)
            return
        }
        if (SessionManager.isPremium) {
            // pixiv 官方会员的热度排序走自己的账号，因此热度排序区保留「pixiv 会员 · 不限」行，
            // 不画假的 0% 借号进度条；但 PRO / MAX 现在还包含 Shaft 独家榜单与云翻译额度倍率，
            // 所以订阅卡片、恢复购买与档位拉取照常开放，不再对官方会员隐藏购买入口。
            renderPremiumShell()
            viewLifecycleOwner.lifecycleScope.launch {
                fetchAndRender(uid, withSpinner = false, pulled = pulled)
            }
            return
        }
        if (withSpinner) showLoading()
        viewLifecycleOwner.lifecycleScope.launch { fetchAndRender(uid, withSpinner, pulled) }
    }

    /**
     * 拉一次并就地重画。
     *
     * @return 在等的那笔单是不是这一次到账了 —— [watchFulfilment] 拿它决定还要不要接着盯。
     */
    private suspend fun fetchAndRender(uid: Long, withSpinner: Boolean, pulled: Boolean): Boolean {
        val result = Client.pixshaft.fetchNana7miQuota(uid)
        if (pulled) baseBind.swipeRefresh.isRefreshing = false
        return when (result) {
            is Nana7miQuotaResult.Success -> {
                var landed = false
                // 服务端此刻认的档位比冷启动缓存的那份新——刚买完还没重启 app 的人，
                // 打开这页就该看到自己已经是订户了。
                result.plan?.let {
                    plan = it
                    bindPlanLabel()
                    setupPlans(V3Palette.from(mContext))
                    // 顺手把缓存刷新了：刚买完的人从这页退回去，侧边栏徽章就已经对了。
                    remoteAppConfig.updateNana7miPlan(uid, it)
                    if (pendingSince > 0L) {
                        val now = it.owned to it.ownedExpiresAt
                        val base = pendingPlan
                        // 到账 = **已经是付费档** 且 和下单前那份不一样。两个条件缺一不可：
                        //  - 光看 isPaid 会误报：一个老订户点开续费页什么都没买，回来第一次
                        //    答复就是 pro，照样成立；
                        //  - 光看「不一样」会漏判方向：过期掉档也是「不一样」，那不是到账。
                        if (base == null) {
                            pendingPlan = now
                        } else if (it.isPaid && now != base) {
                            val waitedSec = ((SystemClock.elapsedRealtime() - pendingSince) / 1000L).coerceAtLeast(0L)
                            val (entry, rankRoute) = subscriptionSource()
                            val arrivedTier = MembershipTier.fromPlanKey(it.owned)
                                .takeIf { tier -> tier != MembershipTier.FREE }
                                ?: MembershipTier.fromPlanKey(pendingTargetPlan)
                                    .takeIf { tier -> tier != MembershipTier.FREE }
                                ?: MembershipTier.PRO
                            analytics.subscriptionFulfilment(
                                entry = entry,
                                rankRoute = rankRoute,
                                previousTier = pendingPreviousTier ?: Analytics.UserTier.FREE,
                                targetTier = arrivedTier,
                                outcome = Analytics.FulfilmentOutcome.ARRIVED,
                                durationSec = waitedSec,
                            )
                            clearPending()
                            landed = true
                            Common.showToast(getString(R.string.nana7mi_usage_plan_arrived))
                        }
                    }
                }
                render(result.quotas, result.serverTime)
                fetchAndRenderTranslate(uid)
                landed
            }
            // 静默刷新失败就当没刷过：屏幕上那份数据还是有效的，把它换成错误页是在
            // 拿走一份能用的东西去换一句「加载失败」。
            else -> {
                if (SessionManager.isPremium) {
                    fetchAndRenderTranslate(uid)
                }
                if (withSpinner) {
                    showError(getString(R.string.nana7mi_usage_error), retryable = true)
                } else if (pulled) {
                    Common.showToast(getString(R.string.nana7mi_usage_refresh_failed))
                }
                false
            }
        }
    }

    /**
     * pixiv 官方会员版的热度排序区：首屏直接展示「pixiv 会员 · 不限」行与订阅方案区，
     * 后台仍拉取服务端档位与云翻译额度，支持购买 Shaft PRO / MAX 解锁独家榜单。
     */
    private fun renderPremiumShell() {
        baseBind.loading.visibility = View.GONE
        baseBind.errorState.visibility = View.GONE
        baseBind.swipeRefresh.visibility = View.VISIBLE
        baseBind.swipeRefresh.isEnabled = true
        baseBind.plansSectionTitle.visibility = View.VISIBLE
        baseBind.planRows.visibility = View.VISIBLE
        baseBind.claimEntry.visibility = View.VISIBLE
        baseBind.usageMotto.visibility = View.VISIBLE
        bindPlanLabel()
        bindPremiumUsageRow()
        scrollToPlansIfRequested()
    }

    private fun bindPremiumUsageRow() {
        val host = baseBind.usageRows
        host.removeAllViews()
        val row = LayoutInflater.from(mContext).inflate(R.layout.item_nana7mi_usage_row, host, false)
        row.setBackgroundResource(WitRowStyle.rowBackground(0, 1))
        row.findViewById<TextView>(R.id.usage_title).apply {
            text = getString(R.string.nana7mi_usage_premium_title)
            // 金色是本仓库里 pixiv Premium 的品牌语义（账号页徽章、头像环同一色），这一行说的
            // 正是他的 pixiv 会员身份，所以用它；不跟主题色走。
            setTextColor(ContextCompat.getColor(mContext, R.color.v3_gold))
        }
        row.findViewById<TextView>(R.id.usage_reset).text =
            getString(R.string.nana7mi_usage_premium_desc)
        row.findViewById<TextView>(R.id.usage_percent).apply {
            text = getString(R.string.nana7mi_usage_unlimited)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTextColor(ContextCompat.getColor(mContext, R.color.v3_text_2))
        }
        row.findViewById<View>(R.id.usage_percent_label).visibility = View.GONE
        row.findViewById<View>(R.id.usage_bar).visibility = View.GONE
        host.addView(row)
        WitRowStyle.applyThemedRowBg(host)
    }

    private fun scrollToPlansIfRequested() {
        if (scrolledToFocusedPlans) return
        val focusTier = activity?.intent?.getStringExtra(EXTRA_FOCUS_TIER)
        if (focusTier.isNullOrBlank()) return
        scrolledToFocusedPlans = true
        baseBind.contentScroll.post {
            if (view == null) return@post
            val targetY = baseBind.plansSectionTitle.top
            if (targetY > 0) {
                baseBind.contentScroll.smoothScrollTo(0, targetY)
            }
        }
    }

    private fun showLoading() {
        baseBind.loading.visibility = View.VISIBLE
        baseBind.swipeRefresh.visibility = View.GONE
        baseBind.errorState.visibility = View.GONE
    }

    private fun showError(message: String, retryable: Boolean) {
        baseBind.loading.visibility = View.GONE
        baseBind.swipeRefresh.visibility = View.GONE
        baseBind.errorState.visibility = View.VISIBLE
        baseBind.errorText.text = message
        baseBind.errorAction.visibility = if (retryable) View.VISIBLE else View.GONE
        baseBind.errorState.isClickable = retryable
    }

    /**
     * 云翻译那一组桶。任何一种拿不到（老服务端 404、服务端关着、网络失败）都只是把这一组
     * 藏起来：它是这页的附属读数，不该让主体的热度排序额度跟着变成「加载失败」。
     */
    private suspend fun fetchAndRenderTranslate(uid: Long) {
        val result = Client.pixshaft.fetchTranslateQuota(uid)
        if (result is Nana7miQuotaResult.Success) {
            renderTranslate(result.quotas, result.serverTime, result.engine)
        } else {
            baseBind.translateSectionTitle.visibility = View.GONE
            baseBind.translateRows.visibility = View.GONE
        }
    }

    private fun renderTranslate(quotas: List<Nana7miQuotaWindow>, serverTime: Long, engine: CloudTranslateEngine?) {
        baseBind.translateSectionTitle.visibility = View.VISIBLE
        // 分组标题带上厂商和模型全名（产品决定可露）；服务端没给就用不带引擎的标题
        baseBind.translateSectionTitle.text = engine?.display
            ?.let { getString(R.string.cloud_translate_usage_section_engine, it) }
            ?: getString(R.string.cloud_translate_usage_section)
        baseBind.translateRows.visibility = View.VISIBLE
        val host = baseBind.translateRows
        host.removeAllViews()
        val inflater = LayoutInflater.from(mContext)
        quotas.forEachIndexed { index, window ->
            val row = inflater.inflate(R.layout.item_nana7mi_usage_row, host, false)
            row.setBackgroundResource(WitRowStyle.rowBackground(index, quotas.size))
            bindRow(row, window, serverTime)
            // 付费档的额度大到翻几页漫画只占不到 1%，百分比向下取整就一直是 0%，看着像没记账。
            // 具体字符数不对外露（产品决定），所以只把「用过但不到 1%」画成「<1%」。
            if (window.remaining != null && window.max > 0 && window.used > 0.0 &&
                (window.used * 100.0 / window.max).toInt() == 0
            ) {
                row.findViewById<TextView>(R.id.usage_percent).text =
                    getString(R.string.cloud_translate_usage_lt1)
            }
            host.addView(row)
        }
        WitRowStyle.applyThemedRowBg(host)
    }

    private fun render(quotas: List<Nana7miQuotaWindow>, serverTime: Long) {
        baseBind.loading.visibility = View.GONE
        baseBind.errorState.visibility = View.GONE
        baseBind.swipeRefresh.visibility = View.VISIBLE
        // 和 [renderPremium] 对称：同一个实例可能先按会员画过一次（进页时是会员），之后静默同步
        // 把会员态刷掉、onResume 重拉走到这里——那些被收起来的块得原样放回来。
        baseBind.swipeRefresh.isEnabled = true
        baseBind.plansSectionTitle.visibility = View.VISIBLE
        baseBind.planRows.visibility = View.VISIBLE
        baseBind.claimEntry.visibility = View.VISIBLE
        baseBind.usageMotto.visibility = View.VISIBLE

        if (SessionManager.isPremium) {
            bindPremiumUsageRow()
        } else {
            val host = baseBind.usageRows
            host.removeAllViews()
            val inflater = LayoutInflater.from(mContext)
            quotas.forEachIndexed { index, window ->
                val row = inflater.inflate(R.layout.item_nana7mi_usage_row, host, false)
                row.setBackgroundResource(WitRowStyle.rowBackground(index, quotas.size))
                bindRow(row, window, serverTime)
                host.addView(row)
            }
            // 分段行的中性底换成主题 tint —— 必须等整组都 addView 完再调一次（见 WitRowStyle 文档）
            WitRowStyle.applyThemedRowBg(baseBind.usageRows)
        }
        scrollToPlansIfRequested()
    }

    private fun bindRow(row: View, window: Nana7miQuotaWindow, serverTime: Long) {
        row.findViewById<TextView>(R.id.usage_title).text = titleOf(window)

        val percentView = row.findViewById<TextView>(R.id.usage_percent)
        val percentLabel = row.findViewById<TextView>(R.id.usage_percent_label)
        val bar = row.findViewById<ProgressBar>(R.id.usage_bar)
        val resetView = row.findViewById<TextView>(R.id.usage_reset)

        // remaining 为 null = 服务端把这只桶关了（不是 0 次可用）。没有分母就没有百分比，
        // 也就没有进度条 —— 这一行降级成一句「不限」，不去编一个 100% 或 0%。
        val unlimited = window.remaining == null || window.max <= 0
        if (unlimited) {
            percentView.text = getString(R.string.nana7mi_usage_unlimited)
            // 「不限」是词不是读数，压回二级字号，别让它顶着 24sp 抢走整页的视觉重心
            percentView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            percentView.setTextColor(ContextCompat.getColor(mContext, R.color.v3_text_2))
            percentLabel.visibility = View.GONE
            bar.visibility = View.GONE
        } else {
            // used 是小数（翻页 0.2 次），向下取整：还没走完一整个百分点就别显示成走完了
            val percent = (window.used * 100.0 / window.max).toInt().coerceIn(0, 100)
            val accent = usageAccent(percent)
            percentView.text = getString(R.string.nana7mi_usage_used_percent, percent)
            percentView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            percentView.setTextColor(accent)
            percentLabel.visibility = View.VISIBLE
            bar.visibility = View.VISIBLE
            bar.progress = percent
            bar.progressTintList = ColorStateList.valueOf(accent)
            bar.progressBackgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(mContext, R.color.v3_progress_track),
            )
        }

        resetView.text = resetTextOf(window, serverTime)
    }

    /**
     * 用量色：[WARN_FROM] 以下是主题色（正常），到了警戒段才走 黄 → 橙 → 红。
     *
     * 两条规矩，都是踩过坑才定的：
     *
     *  1. **正常段不参与插值**，到 [WARN_FROM] 是硬切换。试过让主题色平滑过渡到黄：蓝到黄的
     *     RGB 直线插值必经灰绿，中段直接变成一条脏绿的条。变色是状态变化，本来就该是跳变。
     *  2. **低用量不能染暖色**。试过整条量程都走黄→红，结果 10% 也是黄的 —— 用量还早却先
     *     摆出警示语气，等真的快满了反而没有更强的信号可用了。
     *
     * 警戒段内只在 `v3_gold` 和 `v3_danger` 之间插值，中段自然落在橙 —— 橙不必单独定义，
     * 它就在黄到红的路上。100% 正好是纯红，所以「用尽」也不需要单独一个分支。
     *
     * 进度条和百分比数字共用这一个颜色 —— 两者说的是同一件事，分开染色只会让人以为
     * 它们各自还有别的含义。
     */
    private fun usageAccent(percent: Int): Int {
        if (percent < WARN_FROM) return V3Palette.from(mContext).primary
        return ColorUtils.blendARGB(
            ContextCompat.getColor(mContext, R.color.v3_gold),
            ContextCompat.getColor(mContext, R.color.v3_danger),
            ((percent - WARN_FROM).toFloat() / (100 - WARN_FROM)).coerceIn(0f, 1f),
        )
    }

    /**
     * 已知的桶给专名，未知的按窗口长度兜底。服务端说过「以后加一只桶不需要客户端改」——
     * 这个 else 分支就是那句话在客户端这边的兑现，不能改成 when 穷举。
     */
    private fun titleOf(window: Nana7miQuotaWindow): String = when (window.key) {
        "session" -> getString(R.string.nana7mi_usage_window_session)
        "weekly" -> getString(R.string.nana7mi_usage_window_weekly)
        else -> getString(R.string.nana7mi_usage_window_generic, window.windowHours)
    }

    private fun resetTextOf(window: Nana7miQuotaWindow, serverTime: Long): String {
        // resetsAt 为 null = 当前没有开着的桶（这个号还没借过，或 5 小时那只已经过期）。
        // 那就没有可倒计时的东西 —— 下一次借号才会开新桶。
        val resetsAt = window.resetsAt ?: return getString(R.string.nana7mi_usage_not_started)
        val remainMs = resetsAt - serverTime
        if (remainMs <= 0L) return getString(R.string.nana7mi_usage_resetting)

        // 和额度提示 Snackbar 共用同一份格式化：同一段时间在两处不能有两种说法。
        return getString(
            R.string.nana7mi_usage_resets_in,
            Nana7miQuotaFormat.duration(mContext, remainMs),
        )
    }
}
