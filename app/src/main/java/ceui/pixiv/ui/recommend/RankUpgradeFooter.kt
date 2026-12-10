package ceui.pixiv.ui.recommend

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import androidx.core.graphics.ColorUtils
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.viewbinding.ViewBinding
import ceui.lisa.R
import ceui.lisa.databinding.ItemRankUpgradeFooterBinding
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedRenderer
import ceui.pixiv.feeds.FeedUiState
import ceui.pixiv.feeds.feedRenderer
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.usage.EntitlementSnapshot
import ceui.pixiv.ui.usage.MembershipTier
import ceui.pixiv.ui.usage.PlanBrand
import ceui.pixiv.ui.usage.PlanEntitlements
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.v3Font
import kotlinx.coroutines.launch

/**
 * 付费档榜单预览末尾的内联升级卡（22dp V3 卡片，全跨度 fullSpan）。
 *
 * 相比「滚到底突然弹全屏弹窗」，内联卡不会打断浏览最后几张作品，用户主动点按卡片或按钮再打开
 * [RankUpgradeSheet] 完成了解与升级。
 */
data class RankUpgradeFooterItem(
    val route: TemplateRoute,
    val requiredTier: MembershipTier,
    val previewCount: Int,
) : FeedItem {
    override val feedKey: Any
        get() = "rank_upgrade_footer:${route.name}:${requiredTier.name}"
}

/**
 * 单个榜单页视图生命周期内的门控埋点状态机：
 * - 预览截断曝光（`rank_gate_preview`）与内联卡上屏曝光（`rank_gate_footer_view`）按 `(route, requiredTier)`
 *   去重，避免 RecyclerView 反复滚动或状态重绘把曝光刷成噪音；
 * - 监测从受限态到已解锁态的迁移（`rank_gate_unlocked`）；若会话中途订阅过期重新落回门控态，自动清空去重集。
 */
internal class RankGateTracker(
    private val analytics: Analytics,
    private val currentTier: () -> MembershipTier,
    private val isLoggedIn: () -> Boolean = { SessionManager.isLoggedIn },
) {
    private val seenPreviews = HashSet<String>()
    private val seenFooters = HashSet<String>()
    private val gatedByRoute = HashMap<TemplateRoute, Boolean>()

    private fun userTier(): Analytics.UserTier = Analytics.userTierOf(currentTier(), isLoggedIn())

    private fun dedupKey(route: TemplateRoute, requiredTier: MembershipTier): String =
        "${route.name}:${requiredTier.name}"

    fun onPreviewGated(item: RankUpgradeFooterItem) {
        if (!seenPreviews.add(dedupKey(item.route, item.requiredTier))) return
        analytics.rankGatePreview(
            route = item.route,
            requiredTier = item.requiredTier,
            currentTier = userTier(),
            previewCount = item.previewCount,
        )
    }

    fun onFooterAttached(item: RankUpgradeFooterItem) {
        if (!seenFooters.add(dedupKey(item.route, item.requiredTier))) return
        analytics.rankGateFooterView(
            route = item.route,
            requiredTier = item.requiredTier,
            currentTier = userTier(),
            previewCount = item.previewCount,
        )
    }

    fun onFooterClicked(
        item: RankUpgradeFooterItem,
        method: Analytics.RankGateBlockMethod,
    ) {
        analytics.rankGateBlock(
            route = item.route,
            requiredTier = item.requiredTier,
            currentTier = userTier(),
            trigger = Analytics.RankGateTrigger.PAGINATION,
            method = method,
            previewCount = item.previewCount,
        )
    }

    fun onEntitlementChanged(route: TemplateRoute, snapshot: EntitlementSnapshot) {
        val spec = DiscoverRankPolicy.specOf(route) ?: return
        val nowGated = !snapshot.hasRankAccess(spec.requiredTier)
        val prevGated = gatedByRoute.put(route, nowGated)
        if (prevGated == true && !nowGated) {
            val unlockMethod = if (snapshot.tier.satisfies(spec.requiredTier)) {
                Analytics.RankUnlockMethod.ENTITLEMENT
            } else {
                Analytics.RankUnlockMethod.GATE_DISABLED
            }
            analytics.rankGateUnlocked(
                route = spec.route,
                requiredTier = spec.requiredTier,
                currentTier = Analytics.userTierOf(snapshot.tier, isLoggedIn()),
                method = unlockMethod,
            )
        } else if (prevGated == false && nowGated) {
            val key = dedupKey(spec.route, spec.requiredTier)
            seenPreviews.remove(key)
            seenFooters.remove(key)
        }
    }
}

/**
 * 宿主 Activity 级 ViewModel 持有者：
 * - 多 tab 榜单页（如新作榜 / 年代榜 / 壁纸榜 / 系列榜 / 人气画师）内各子页签共享同一份去重状态，
 *   切页或支付返回时 `rank_gate_preview`、`rank_gate_footer_view`、`rank_gate_unlocked` 只记一次；
 * - 跨转屏与后台视图重建保留 `gatedByRoute`，去微信付款期间即便页面视图被回收，回来解锁仍能记上。
 */
internal class RankGateTrackerHolder : ViewModel() {
    private var tracker: RankGateTracker? = null

    fun getOrCreate(
        analytics: Analytics,
        currentTier: () -> MembershipTier,
        isLoggedIn: () -> Boolean = { SessionManager.isLoggedIn },
    ): RankGateTracker = tracker ?: RankGateTracker(
        analytics = analytics,
        currentTier = currentTier,
        isLoggedIn = isLoggedIn,
    ).also { tracker = it }
}

private val RANK_GATE_TRACKER_FACTORY = object : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T = RankGateTrackerHolder() as T
}

private fun Fragment.rankGateTracker(
    analytics: Analytics,
    entitlements: PlanEntitlements,
): RankGateTracker? {
    val owner = activity ?: (if (isAdded) this else return null)
    return ViewModelProvider(owner, RANK_GATE_TRACKER_FACTORY)[RankGateTrackerHolder::class.java]
        .getOrCreate(analytics, entitlements::currentTier)
}

/** 记录选择器或专题操作被门控拦截，供触发 [RankUpgradeSheet] 前统一调用。 */
internal fun trackRankGateActionBlock(
    analytics: Analytics,
    entitlements: PlanEntitlements,
    route: TemplateRoute,
    trigger: Analytics.RankGateTrigger,
    method: Analytics.RankGateBlockMethod,
) {
    val spec = DiscoverRankPolicy.specOf(route) ?: return
    analytics.rankGateBlock(
        route = spec.route,
        requiredTier = spec.requiredTier,
        currentTier = Analytics.userTierOf(entitlements.currentTier(), SessionManager.isLoggedIn),
        trigger = trigger,
        method = method,
    )
}

internal fun Fragment.rankUpgradeFooterRenderer(
    analytics: Analytics,
    entitlements: PlanEntitlements,
    onUpgrade: (RankUpgradeFooterItem) -> Boolean,
): FeedRenderer<out FeedItem, out ViewBinding> {
    val tracker = rankGateTracker(analytics, entitlements)
    return feedRenderer<RankUpgradeFooterItem, ItemRankUpgradeFooterBinding>(
        inflate = ItemRankUpgradeFooterBinding::inflate,
        fullSpan = true,
        create = { cell ->
            val b = cell.binding
            val ctx = b.root.context
            b.tierPill.typeface = ctx.v3Font(700)
            b.upgradeTitle.typeface = ctx.v3Font(700)
            b.upgradeCta.typeface = ctx.v3Font(700)
            b.upgradeCta.pressScale()
            b.upgradeCard.setOnClickListener {
                cell.itemOrNull?.let { item ->
                    if (onUpgrade(item)) {
                        tracker?.onFooterClicked(item, Analytics.RankGateBlockMethod.CARD)
                    }
                }
            }
            b.upgradeCta.setOnClickListener {
                cell.itemOrNull?.let { item ->
                    if (onUpgrade(item)) {
                        tracker?.onFooterClicked(item, Analytics.RankGateBlockMethod.CTA)
                    }
                }
            }
        },
        attach = { cell ->
            cell.itemOrNull?.let { item -> tracker?.onFooterAttached(item) }
        },
    ) { cell ->
        val b = cell.binding
        val item = cell.item
        val ctx = b.root.context
        val palette = V3Palette.from(ctx)
        val spec = DiscoverRankPolicy.specOf(item.route)
        val brand = item.requiredTier.brand ?: PlanBrand.PRO

        val cardRadius = ctx.dpF(22f)
        val cardTint = ColorUtils.compositeColors(brand.withAlpha(if (palette.isDark) 0.10f else 0.06f), palette.cardFill)
        val cardFill = GradientDrawable().apply {
            cornerRadius = cardRadius
            setColor(cardTint)
            setStroke(ctx.hairlinePx(), brand.withAlpha(if (palette.isDark) 0.34f else 0.24f))
        }
        val cardMask = GradientDrawable().apply {
            cornerRadius = cardRadius
            setColor(Color.WHITE)
        }
        b.upgradeCard.background = RippleDrawable(
            ColorStateList.valueOf(brand.withAlpha(0.16f)),
            cardFill,
            cardMask,
        )

        b.tierPill.text = item.requiredTier.badgeLabel.orEmpty()
        b.tierPill.setTextColor(Color.WHITE)
        b.tierPill.background = GradientDrawable().apply {
            cornerRadius = 999f
            setColor(brand.solidFill)
        }

        b.previewHint.text = ctx.getString(R.string.rank_gate_preview_hint, item.previewCount)

        val rankTitle = spec?.let { ctx.getString(it.titleRes) }.orEmpty()
        b.upgradeTitle.text = spec?.let { ctx.getString(it.unlockHeadlineRes, rankTitle) }.orEmpty()
        b.upgradeDesc.text = spec?.let { ctx.getString(it.benefitLineRes) }.orEmpty()

        b.upgradeCta.text = ctx.getString(
            if (item.requiredTier == MembershipTier.MAX) {
                R.string.rank_gate_footer_cta_max
            } else {
                R.string.rank_gate_footer_cta_pro
            },
        )
        b.upgradeCta.setTextColor(Color.WHITE)
        val ctaFill = GradientDrawable().apply {
            cornerRadius = 999f
            setColor(brand.solidFill)
        }
        val ctaMask = GradientDrawable().apply {
            cornerRadius = 999f
            setColor(Color.WHITE)
        }
        b.upgradeCta.background = RippleDrawable(
            ColorStateList.valueOf(ColorUtils.setAlphaComponent(brand.base, 56)),
            ctaFill,
            ctaMask,
        )
    }
}

/** 当前榜单路由是否处于「免费预览门控」态（需要订阅且用户未满足该档位）。 */
internal fun isRankPreviewGated(
    route: TemplateRoute?,
    entitlements: PlanEntitlements,
): Boolean {
    val spec = DiscoverRankPolicy.specOf(route) ?: return false
    return !entitlements.hasAccess(spec.requiredTier)
}

/**
 * 统一裁剪预览列表并按需附加 [RankUpgradeFooterItem]。
 * - 未命中门控或已解锁：原样返回 [visibleItems]，零分配；
 * - 命中门控：截取前 [RankAccessSpec.previewLimit] 条真实内容，若其后仍有更多内容则附加内联升级卡。
 */
internal fun applyRankPreviewGate(
    route: TemplateRoute?,
    entitlements: PlanEntitlements,
    visibleItems: List<FeedItem>,
    state: FeedUiState,
    isAuxiliaryItem: (FeedItem) -> Boolean = { false },
    onPreviewGated: ((RankUpgradeFooterItem) -> Unit)? = null,
): List<FeedItem> {
    val spec = DiscoverRankPolicy.specOf(route) ?: return visibleItems
    if (entitlements.hasAccess(spec.requiredTier)) return visibleItems
    val slice = DiscoverRankPolicy.sliceForPreview(
        visibleItems = visibleItems,
        reachedEnd = state.reachedEnd,
        previewLimit = spec.previewLimit,
        isAuxiliaryItem = isAuxiliaryItem,
    )
    return if (slice.hasMoreBehindGate) {
        val footer = RankUpgradeFooterItem(
            route = spec.route,
            requiredTier = spec.requiredTier,
            previewCount = slice.previewContentCount,
        )
        onPreviewGated?.invoke(footer)
        slice.items + footer
    } else {
        slice.items
    }
}

/**
 * Fragment 便捷入口：在 [applyRankPreviewGate] 的基础上，自动按当前视图去重上报一次
 * `rank_gate_preview`（仅在确实命中预览截断态时记）。
 */
internal fun Fragment.applyRankPreviewGate(
    route: TemplateRoute?,
    entitlements: PlanEntitlements,
    analytics: Analytics,
    visibleItems: List<FeedItem>,
    state: FeedUiState,
    isAuxiliaryItem: (FeedItem) -> Boolean = { false },
): List<FeedItem> {
    val tracker = if (route != null) rankGateTracker(analytics, entitlements) else null
    return applyRankPreviewGate(
        route = route,
        entitlements = entitlements,
        visibleItems = visibleItems,
        state = state,
        isAuxiliaryItem = isAuxiliaryItem,
        onPreviewGated = { footer -> tracker?.onPreviewGated(footer) },
    )
}

/**
 * 在 Fragment 视图生命周期（STARTED）内订阅权益变化：
 * 用户去借号用量页买完订阅或激活体验卡回来，榜单原地解锁并继续翻页，无需重进或刷新。
 * 传入 [route] 与 [analytics] 时，同时监测从受限态到解锁态的迁移并记 `rank_gate_unlocked`。
 */
internal fun Fragment.observeRankEntitlement(
    entitlements: PlanEntitlements,
    route: TemplateRoute? = null,
    analytics: Analytics? = null,
    onChanged: (EntitlementSnapshot) -> Unit,
) {
    val tracker = if (route != null && analytics != null) rankGateTracker(analytics, entitlements) else null
    var last: EntitlementSnapshot? = null
    viewLifecycleOwner.lifecycleScope.launch {
        viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            entitlements.currentSnapshot()
            entitlements.snapshot.collect { current ->
                if (current != last) {
                    last = current
                    if (route != null) tracker?.onEntitlementChanged(route, current)
                    onChanged(current)
                }
            }
        }
    }
}
