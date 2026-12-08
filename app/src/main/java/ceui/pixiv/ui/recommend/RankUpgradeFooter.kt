package ceui.pixiv.ui.recommend

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import androidx.core.graphics.ColorUtils
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.viewbinding.ViewBinding
import ceui.lisa.R
import ceui.lisa.databinding.ItemRankUpgradeFooterBinding
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedRenderer
import ceui.pixiv.feeds.FeedUiState
import ceui.pixiv.feeds.feedRenderer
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

internal fun Fragment.rankUpgradeFooterRenderer(
    onUpgrade: (RankUpgradeFooterItem) -> Unit,
): FeedRenderer<out FeedItem, out ViewBinding> =
    feedRenderer<RankUpgradeFooterItem, ItemRankUpgradeFooterBinding>(
        inflate = ItemRankUpgradeFooterBinding::inflate,
        fullSpan = true,
        create = { cell ->
            val b = cell.binding
            val ctx = b.root.context
            b.tierPill.typeface = ctx.v3Font(700)
            b.upgradeTitle.typeface = ctx.v3Font(700)
            b.upgradeCta.typeface = ctx.v3Font(700)
            b.upgradeCta.pressScale()
            b.upgradeCard.setOnClickListener { cell.itemOrNull?.let(onUpgrade) }
            b.upgradeCta.setOnClickListener { cell.itemOrNull?.let(onUpgrade) }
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
        slice.items + RankUpgradeFooterItem(
            route = spec.route,
            requiredTier = spec.requiredTier,
            previewCount = slice.previewContentCount,
        )
    } else {
        slice.items
    }
}

/**
 * 在 Fragment 视图生命周期（STARTED）内订阅权益变化：
 * 用户去借号用量页买完订阅或激活体验卡回来，榜单原地解锁并继续翻页，无需重进或刷新。
 */
internal fun Fragment.observeRankEntitlement(
    entitlements: PlanEntitlements,
    onChanged: (EntitlementSnapshot) -> Unit,
) {
    var last: EntitlementSnapshot? = null
    viewLifecycleOwner.lifecycleScope.launch {
        viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            entitlements.currentSnapshot()
            entitlements.snapshot.collect { current ->
                if (current != last) {
                    last = current
                    onChanged(current)
                }
            }
        }
    }
}
