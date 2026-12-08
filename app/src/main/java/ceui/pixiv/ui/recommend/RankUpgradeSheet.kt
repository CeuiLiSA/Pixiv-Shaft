package ceui.pixiv.ui.recommend

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.os.bundleOf
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.search.v3.V3BottomSheetBase
import ceui.pixiv.ui.usage.EntitlementSnapshot
import ceui.pixiv.ui.usage.MembershipTier
import ceui.pixiv.ui.usage.Nana7miUsageFragment
import ceui.pixiv.ui.usage.PlanBrand
import ceui.pixiv.ui.usage.PlanEntitlements
import com.google.android.material.bottomsheet.BottomSheetBehavior
import ceui.pixiv.witstudio.theme.IconButton
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.card
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.iconTile
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import java.util.Locale
import javax.inject.Inject

/**
 * 榜单分级升级说明 Sheet（V3 弹窗配方）。
 *
 * 信息次序严格遵循 `docs/v3-design-philosophy.md`：
 * 标题 → 当前方案状态 → 权益清单卡（22dp）→ 唯一实色主操作（前往开通/升级）→ 可选静默次操作（推介计划免费体验卡）。
 */
@AndroidEntryPoint
class RankUpgradeSheet : V3BottomSheetBase() {

    enum class Trigger {
        PAGINATION,
        PICKER,
        TOPIC_ACTION,
    }

    @Inject lateinit var entitlements: PlanEntitlements

    override val maxHeightFraction: Float = 0.88f

    private var contentHost: FrameLayout? = null
    private var lastRenderedSnapshot: EntitlementSnapshot? = null

    private val route: TemplateRoute?
        get() = arguments?.getString(ARG_ROUTE)?.let { name ->
            runCatching { TemplateRoute.valueOf(name) }.getOrNull()
        }

    private val trigger: Trigger
        get() = arguments?.getString(ARG_TRIGGER)?.let { name ->
            runCatching { Trigger.valueOf(name) }.getOrNull()
        } ?: Trigger.PAGINATION

    private val previewCount: Int
        get() = arguments?.getInt(ARG_PREVIEW_COUNT, 0) ?: 0

    override fun onStart() {
        super.onStart()
        val sheet = dialog?.findViewById<View>(
            com.google.android.material.R.id.design_bottom_sheet,
        ) ?: return
        BottomSheetBehavior.from(sheet).maxWidth = requireContext().dp(MAX_SHEET_WIDTH_DP)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = FrameLayout(requireContext()).also { host ->
        contentHost = host
        val initial = entitlements.currentSnapshot()
        lastRenderedSnapshot = initial
        render(host, initial)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val spec = DiscoverRankPolicy.specOf(route)
        if (spec == null) {
            dismissAllowingStateLoss()
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                entitlements.currentSnapshot()
                entitlements.snapshot.collect { snapshot ->
                    if (snapshot.hasRankAccess(spec.requiredTier)) {
                        dismissAllowingStateLoss()
                    } else if (snapshot != lastRenderedSnapshot) {
                        lastRenderedSnapshot = snapshot
                        contentHost?.let { render(it, snapshot) }
                    }
                }
            }
        }
    }

    override fun onDestroyView() {
        contentHost = null
        lastRenderedSnapshot = null
        super.onDestroyView()
    }

    private fun render(host: FrameLayout, snapshot: EntitlementSnapshot) {
        val ctx = requireContext()
        val spec = DiscoverRankPolicy.specOf(route) ?: return
        val required = spec.requiredTier
        val brand = required.brand ?: PlanBrand.PRO
        val v3 = V3Palette.from(ctx)
        val currentTier = snapshot.tier
        val tierName = required.badgeLabel.orEmpty()
        val rankTitle = ctx.getString(spec.titleRes)
        val effectivePreviewCount = previewCount.takeIf { it > 0 } ?: spec.previewLimit

        host.removeAllViews()
        host.background = GradientDrawable().apply {
            val r = ctx.dpF(28f)
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            setColor(ctx.color(R.color.v3_bg))
        }

        val column = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(24), ctx.dp(10), ctx.dp(24), ctx.dp(24))
        }
        val scroll = ScrollView(ctx).apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(column, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        host.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 顶部拖拽条
        column.addView(
            View(ctx).apply {
                background = shape(ctx.dpF(2f), v3.cardHairline)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(ctx.dp(34), ctx.dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = ctx.dp(10)
            },
        )

        // 顶行：异形图标块 + 品牌档位胶囊 + 48dp 关闭按钮
        val headerRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(
            ctx.iconTile(
                icon = R.drawable.baseline_auto_awesome_24,
                size = 44,
                tint = brand.text(v3.isDark),
                fill = brand.withAlpha(if (v3.isDark) 0.22f else 0.13f),
            ),
            LinearLayout.LayoutParams(ctx.dp(44), ctx.dp(44)),
        )
        headerRow.addView(
            TextView(ctx).apply {
                text = tierName
                typeface = ctx.v3Font(700)
                textSize = 11f
                letterSpacing = 0.08f
                isAllCaps = true
                setTextColor(Color.WHITE)
                setPadding(ctx.dp(10), ctx.dp(4), ctx.dp(10), ctx.dp(4))
                background = shape(999f, brand.solidFill)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = ctx.dp(12)
            },
        )
        headerRow.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))
        headerRow.addView(
            IconButton(
                context = ctx,
                drawable = R.drawable.ic_close_black_24dp,
                description = ctx.getString(R.string.rank_gate_sheet_close),
                tint = ctx.color(R.color.v3_text_2),
            ).apply {
                setOnClickListener { dismissAllowingStateLoss() }
            },
            LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(48)),
        )
        column.addView(headerRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 标题
        val titleText = when (trigger) {
            Trigger.PICKER -> ctx.getString(R.string.rank_gate_sheet_title_picker, tierName)
            Trigger.TOPIC_ACTION -> ctx.getString(R.string.rank_gate_sheet_title_topic, tierName)
            Trigger.PAGINATION -> ctx.getString(R.string.rank_gate_sheet_title_pagination, rankTitle)
        }
        column.addView(
            ctx.label(titleText, size = 21f, weight = 700, color = ctx.color(R.color.v3_text_1)).apply {
                lineHeightRatio(1.3f)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = ctx.dp(14)
            },
        )

        // 当前状态说明
        val statusText = when {
            SessionManager.loggedInUid <= 0L -> ctx.getString(R.string.rank_gate_sheet_status_guest, effectivePreviewCount)
            currentTier == MembershipTier.PRO && required == MembershipTier.MAX ->
                ctx.getString(R.string.rank_gate_sheet_status_pro_to_max)
            else -> ctx.getString(R.string.rank_gate_sheet_status_free, effectivePreviewCount)
        }
        column.addView(
            ctx.label(statusText, size = 13f, weight = 400, color = ctx.color(R.color.v3_text_2)).apply {
                lineHeightRatio(1.5f)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = ctx.dp(6)
            },
        )

        // 22dp 权益摘要卡片
        val perksCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = ctx.card(22)
            setPadding(ctx.dp(18), ctx.dp(16), ctx.dp(18), ctx.dp(16))
        }
        val perks = listOf(
            ctx.getString(spec.benefitLineRes),
            ctx.getString(
                if (required == MembershipTier.MAX) {
                    R.string.rank_gate_sheet_perk_ranks_max
                } else {
                    R.string.rank_gate_sheet_perk_ranks_pro
                },
            ),
            ctx.getString(
                if (required == MembershipTier.MAX) {
                    R.string.rank_gate_sheet_perk_quota_max
                } else {
                    R.string.rank_gate_sheet_perk_quota_pro
                },
            ),
        )
        val checkColor = brand.text(v3.isDark)
        perks.forEachIndexed { idx, line ->
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
            }
            row.addView(
                ctx.label(ctx.getString(R.string.nana7mi_usage_plan_feature_check), size = 14f, weight = 700, color = checkColor),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = ctx.dp(10)
                },
            )
            row.addView(
                ctx.label(line, size = 13.5f, weight = 400, color = ctx.color(R.color.v3_text_1)).apply {
                    lineHeightRatio(1.45f)
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            perksCard.addView(
                row,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (idx > 0) topMargin = ctx.dp(12)
                },
            )
        }
        column.addView(
            perksCard,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = ctx.dp(18)
            },
        )

        // 唯一实色主操作：前往开通/升级
        val ctaLabel = ctx.getString(
            if (currentTier == MembershipTier.PRO && required == MembershipTier.MAX) {
                R.string.rank_gate_sheet_cta_upgrade
            } else {
                R.string.rank_gate_sheet_cta_unlock
            },
            tierName,
        )
        val primaryCta = ctx.label(ctaLabel, size = 15f, weight = 700, color = Color.WHITE).apply {
            gravity = Gravity.CENTER
            minHeight = ctx.dp(52)
            setPadding(ctx.dp(20), ctx.dp(14), ctx.dp(20), ctx.dp(14))
            val fill = shape(999f, brand.solidFill)
            val mask = shape(999f, Color.WHITE)
            background = RippleDrawable(
                ColorStateList.valueOf(ColorUtils.setAlphaComponent(brand.base, 56)),
                fill,
                mask,
            )
            isClickable = true
            isFocusable = true
            pressScale()
            setOnClickListener { openSubscriptionPage(spec.route, required) }
        }
        column.addView(
            primaryCta,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = ctx.dp(20)
            },
        )

        // 可选静默次操作：推介计划免费体验卡（仅在服务端开启推介活动时出现）
        if (entitlements.referralAvailable) {
            val secondaryCta = ctx.label(
                ctx.getString(R.string.rank_gate_sheet_cta_referral),
                size = 13.5f,
                weight = 600,
                color = v3.textAccent,
            ).apply {
                gravity = Gravity.CENTER
                minHeight = ctx.dp(48)
                setPadding(ctx.dp(16), ctx.dp(10), ctx.dp(16), ctx.dp(10))
                background = ctx.ripple(null, shape(999f, Color.WHITE))
                isClickable = true
                isFocusable = true
                setOnClickListener { openReferralPlan() }
            }
            column.addView(
                secondaryCta,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = ctx.dp(6)
                },
            )
        }
    }

    private fun openSubscriptionPage(sourceRoute: TemplateRoute, requiredTier: MembershipTier) {
        val ctx = context ?: return
        val entry = "rank_gate:${sourceRoute.name.lowercase(Locale.ROOT)}"
        startActivity(
            Intent(ctx, TemplateActivity::class.java).apply {
                putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.NANA7MI_USAGE.key)
                putExtra(Nana7miUsageFragment.EXTRA_CHECKOUT_ENTRY, entry)
                putExtra(Nana7miUsageFragment.EXTRA_FOCUS_TIER, requiredTier.planKey)
            },
        )
        dismissAllowingStateLoss()
    }

    private fun openReferralPlan() {
        val ctx = context ?: return
        startActivity(
            Intent(ctx, TemplateActivity::class.java).apply {
                putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.REFERRAL_PLAN.key)
            },
        )
        dismissAllowingStateLoss()
    }

    companion object {
        private const val TAG = "RankUpgradeSheet"
        private const val MAX_SHEET_WIDTH_DP = 520
        private const val ARG_ROUTE = "rank_upgrade_route"
        private const val ARG_TRIGGER = "rank_upgrade_trigger"
        private const val ARG_PREVIEW_COUNT = "rank_upgrade_preview_count"

        @JvmStatic
        fun show(
            fm: FragmentManager,
            route: TemplateRoute,
            trigger: Trigger = Trigger.PAGINATION,
            previewCount: Int = 0,
        ) {
            if (fm.isStateSaved || fm.findFragmentByTag(TAG) != null) return
            if (DiscoverRankPolicy.specOf(route) == null) return
            RankUpgradeSheet().apply {
                arguments = bundleOf(
                    ARG_ROUTE to route.name,
                    ARG_TRIGGER to trigger.name,
                    ARG_PREVIEW_COUNT to previewCount,
                )
            }.show(fm, TAG)
        }
    }
}

/**
 * 统一挂载到宿主 Activity 的 [FragmentManager]：
 * 父页面（筛选条）与子页签（Feed 底部升级卡）共用同一 TAG 去重，避免连点弹出双层 Sheet。
 */
internal fun Fragment.showRankUpgradeSheet(
    route: TemplateRoute,
    trigger: RankUpgradeSheet.Trigger = RankUpgradeSheet.Trigger.PAGINATION,
    previewCount: Int = 0,
) {
    val fm = activity?.supportFragmentManager ?: childFragmentManager
    RankUpgradeSheet.show(fm, route, trigger, previewCount)
}
