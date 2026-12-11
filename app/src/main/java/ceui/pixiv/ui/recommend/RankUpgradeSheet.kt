package ceui.pixiv.ui.recommend

import android.annotation.SuppressLint
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import androidx.core.os.bundleOf
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.analytics.screenName
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.referral.ReferralPlanFragment
import ceui.pixiv.ui.search.v3.V3BottomSheetBase
import ceui.pixiv.ui.usage.EntitlementSnapshot
import ceui.pixiv.ui.usage.MembershipTier
import ceui.pixiv.ui.usage.Nana7miUsageFragment
import ceui.pixiv.ui.usage.PlanBrand
import ceui.pixiv.ui.usage.PlanEntitlements
import ceui.pixiv.witstudio.theme.IconButton
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.card
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.iconTile
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import com.google.android.material.bottomsheet.BottomSheetBehavior
import dagger.hilt.android.AndroidEntryPoint
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.launch

/**
 * 榜单分级升级说明 Sheet（V3 弹窗配方）。
 *
 * 统一在同一张弹窗内并列展示 PRO 与 MAX 两档方案及各自选中态，避免用户只看单档介绍开通 PRO 后
 * 才发现部分深度榜单仍需 MAX：
 * 顶行（本榜所需档位）→ 标题 → 当前方案状态 → PRO / MAX 可选方案卡（带明确选中态与价格）
 * → 分层权益对比卡（22dp，始终列明 PRO 6 项与 MAX 8 项深度榜单及标签专题边界）→ 唯一实色主操作 → 可选推介计划入口。
 */
@AndroidEntryPoint
class RankUpgradeSheet : V3BottomSheetBase() {

    enum class Trigger {
        PAGINATION,
        PICKER,
        TOPIC_ACTION,
    }

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    override val maxHeightFraction: Float = 0.88f

    private var contentHost: FrameLayout? = null
    private var lastRenderedSnapshot: EntitlementSnapshot? = null
    private var selectedTier: MembershipTier? = null
    private var sheetViewLogged: Boolean = false
    private var shownAtElapsedMs: Long = 0L
    private var dismissReason: Analytics.RankUpgradeDismissReason? = null
    private var dismissLogged: Boolean = false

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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        selectedTier = savedInstanceState?.getString(STATE_SELECTED_TIER)?.let { name ->
            runCatching { MembershipTier.valueOf(name) }.getOrNull()
        }
        sheetViewLogged = savedInstanceState?.getBoolean(STATE_VIEW_LOGGED, false) ?: false
        shownAtElapsedMs = savedInstanceState?.getLong(STATE_SHOWN_AT_ELAPSED_MS, 0L) ?: 0L
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        selectedTier?.let { outState.putString(STATE_SELECTED_TIER, it.name) }
        outState.putBoolean(STATE_VIEW_LOGGED, sheetViewLogged)
        outState.putLong(STATE_SHOWN_AT_ELAPSED_MS, shownAtElapsedMs)
    }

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
        if (!sheetViewLogged) {
            val initial = lastRenderedSnapshot ?: entitlements.currentSnapshot()
            if (!initial.hasRankAccess(spec.requiredTier)) {
                sheetViewLogged = true
                shownAtElapsedMs = SystemClock.elapsedRealtime()
                val effectivePreviewCount = previewCount.takeIf { it > 0 } ?: spec.previewLimit
                val initialSelected = resolveRankUpgradeSelectedTier(
                    currentTier = initial.tier,
                    requiredTier = spec.requiredTier,
                    preferredTier = selectedTier,
                )
                analytics.rankUpgradeSheetView(
                    route = spec.route,
                    requiredTier = spec.requiredTier,
                    currentTier = Analytics.userTierOf(initial.tier, SessionManager.loggedInUid > 0L),
                    selectedTier = initialSelected,
                    trigger = trigger.toAnalytics(),
                    referralAvailable = entitlements.referralAvailable,
                    previewCount = effectivePreviewCount,
                )
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                entitlements.currentSnapshot()
                entitlements.snapshot.collect { snapshot ->
                    if (snapshot.hasRankAccess(spec.requiredTier)) {
                        dismissReason = Analytics.RankUpgradeDismissReason.UNLOCKED
                        dismissAllowingStateLoss()
                    } else if (snapshot != lastRenderedSnapshot) {
                        lastRenderedSnapshot = snapshot
                        contentHost?.let { render(it, snapshot) }
                    }
                }
            }
        }
    }

    override fun onDismiss(dialog: DialogInterface) {
        if (!dismissLogged && sheetViewLogged && activity?.isChangingConfigurations != true) {
            dismissLogged = true
            val spec = DiscoverRankPolicy.specOf(route)
            if (spec != null) {
                val tier = lastRenderedSnapshot?.tier ?: entitlements.currentTier()
                val currentSelected = resolveRankUpgradeSelectedTier(
                    currentTier = tier,
                    requiredTier = spec.requiredTier,
                    preferredTier = selectedTier,
                )
                analytics.rankUpgradeSheetDismiss(
                    route = spec.route,
                    requiredTier = spec.requiredTier,
                    currentTier = Analytics.userTierOf(tier, SessionManager.loggedInUid > 0L),
                    selectedTier = currentSelected,
                    trigger = trigger.toAnalytics(),
                    reason = dismissReason ?: Analytics.RankUpgradeDismissReason.OUTSIDE_OR_BACK,
                    durationSec = dwellDurationSec(),
                )
            }
        }
        super.onDismiss(dialog)
    }

    override fun onDestroyView() {
        contentHost = null
        lastRenderedSnapshot = null
        super.onDestroyView()
    }

    private fun render(host: FrameLayout, snapshot: EntitlementSnapshot) {
        val ctx = requireContext()
        val spec = DiscoverRankPolicy.specOf(route) ?: return
        val effectivePreviewCount = previewCount.takeIf { it > 0 } ?: spec.previewLimit
        val resolvedSelected = resolveRankUpgradeSelectedTier(
            currentTier = snapshot.tier,
            requiredTier = spec.requiredTier,
            preferredTier = selectedTier,
        )
        selectedTier = resolvedSelected

        val sheetView = RankUpgradeSheetView(
            context = ctx,
            spec = spec,
            trigger = trigger,
            currentTier = snapshot.tier,
            isGuest = SessionManager.loggedInUid <= 0L,
            previewCount = effectivePreviewCount,
            referralAvailable = entitlements.referralAvailable,
            initialSelectedTier = resolvedSelected,
            onSelectionChanged = { newTier ->
                if (dismissReason != null) return@RankUpgradeSheetView
                selectedTier = newTier
                analytics.rankUpgradeTierSelect(
                    route = spec.route,
                    requiredTier = spec.requiredTier,
                    currentTier = Analytics.userTierOf(snapshot.tier, SessionManager.loggedInUid > 0L),
                    selectedTier = newTier,
                    trigger = trigger.toAnalytics(),
                )
            },
            onCheckout = { tier -> openSubscriptionPage(spec, snapshot.tier, tier) },
            onOpenReferral = { openReferralPlan(spec, snapshot.tier) },
            onClose = {
                if (dismissReason != null) return@RankUpgradeSheetView
                dismissReason = Analytics.RankUpgradeDismissReason.CLOSE_BUTTON
                dismissAllowingStateLoss()
            },
        )

        host.removeAllViews()
        host.addView(
            sheetView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
    }

    private fun dwellDurationSec(): Long {
        val start = shownAtElapsedMs
        if (start <= 0L) return 0L
        return ((SystemClock.elapsedRealtime() - start) / 1000L).coerceAtLeast(0L)
    }

    private fun Trigger.toAnalytics(): Analytics.RankGateTrigger = when (this) {
        Trigger.PAGINATION -> Analytics.RankGateTrigger.PAGINATION
        Trigger.PICKER -> Analytics.RankGateTrigger.PICKER
        Trigger.TOPIC_ACTION -> Analytics.RankGateTrigger.TOPIC_ACTION
    }

    private fun openSubscriptionPage(
        spec: RankAccessSpec,
        currentTier: MembershipTier,
        targetTier: MembershipTier,
    ) {
        if (dismissReason != null) return
        val ctx = context ?: return
        dismissReason = Analytics.RankUpgradeDismissReason.CHECKOUT
        analytics.rankUpgradeCtaClick(
            action = Analytics.RankUpgradeCtaAction.CHECKOUT,
            route = spec.route,
            requiredTier = spec.requiredTier,
            currentTier = Analytics.userTierOf(currentTier, SessionManager.loggedInUid > 0L),
            selectedTier = targetTier,
            trigger = trigger.toAnalytics(),
            durationSec = dwellDurationSec(),
        )
        val entry = "rank_gate:${spec.route.name.lowercase(Locale.ROOT)}"
        startActivity(
            Intent(ctx, TemplateActivity::class.java).apply {
                putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.NANA7MI_USAGE.key)
                putExtra(Nana7miUsageFragment.EXTRA_CHECKOUT_ENTRY, entry)
                putExtra(Nana7miUsageFragment.EXTRA_FOCUS_TIER, targetTier.planKey)
            },
        )
        dismissAllowingStateLoss()
    }

    private fun openReferralPlan(spec: RankAccessSpec, currentTier: MembershipTier) {
        if (dismissReason != null) return
        val ctx = context ?: return
        val currentSelected = resolveRankUpgradeSelectedTier(
            currentTier = currentTier,
            requiredTier = spec.requiredTier,
            preferredTier = selectedTier,
        )
        dismissReason = Analytics.RankUpgradeDismissReason.REFERRAL
        analytics.rankUpgradeCtaClick(
            action = Analytics.RankUpgradeCtaAction.REFERRAL,
            route = spec.route,
            requiredTier = spec.requiredTier,
            currentTier = Analytics.userTierOf(currentTier, SessionManager.loggedInUid > 0L),
            selectedTier = currentSelected,
            trigger = trigger.toAnalytics(),
            durationSec = dwellDurationSec(),
        )
        startActivity(
            Intent(ctx, TemplateActivity::class.java).apply {
                putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.REFERRAL_PLAN.key)
                putExtra(ReferralPlanFragment.EXTRA_REFERRAL_ENTRY, "rank_gate:${spec.route.screenName}")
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
        private const val STATE_SELECTED_TIER = "rank_upgrade_selected_tier"
        private const val STATE_VIEW_LOGGED = "rank_upgrade_view_logged"
        private const val STATE_SHOWN_AT_ELAPSED_MS = "rank_upgrade_shown_at_elapsed_ms"

        @JvmStatic
        fun show(
            fm: FragmentManager,
            route: TemplateRoute,
            trigger: Trigger = Trigger.PAGINATION,
            previewCount: Int = 0,
        ): Boolean {
            if (fm.isStateSaved || fm.findFragmentByTag(TAG) != null) return false
            if (DiscoverRankPolicy.specOf(route) == null) return false
            RankUpgradeSheet().apply {
                arguments = bundleOf(
                    ARG_ROUTE to route.name,
                    ARG_TRIGGER to trigger.name,
                    ARG_PREVIEW_COUNT to previewCount,
                )
            }.show(fm, TAG)
            return true
        }
    }
}

/**
 * 统一 PRO / MAX 对比升级弹窗的纯视图实现（与 Fragment 生命周期解耦，便于单元测试与无闪烁原地切档）。
 */
@SuppressLint("ViewConstructor")
internal class RankUpgradeSheetView(
    context: Context,
    private val spec: RankAccessSpec,
    private val trigger: RankUpgradeSheet.Trigger,
    private val currentTier: MembershipTier,
    isGuest: Boolean,
    previewCount: Int,
    referralAvailable: Boolean,
    initialSelectedTier: MembershipTier,
    private val onSelectionChanged: (MembershipTier) -> Unit,
    private val onCheckout: (MembershipTier) -> Unit,
    onOpenReferral: () -> Unit,
    onClose: () -> Unit,
) : FrameLayout(context) {

    var selectedTier: MembershipTier = resolveRankUpgradeSelectedTier(
        currentTier = currentTier,
        requiredTier = spec.requiredTier,
        preferredTier = initialSelectedTier,
    )
        private set

    private val v3 = V3Palette.from(context)

    @ColorInt
    private val sheetBg = context.color(R.color.v3_bg)

    private val proCard: PlanCardHolder
    private val maxCard: PlanCardHolder
    private val currentRankRow: PerkRowHolder
    private val quotaRow: PerkRowHolder
    private val proRanksRow: PerkRowHolder
    private val exclusionDivider: View
    private val maxRanksRow: PerkRowHolder
    private val primaryCta: TextView

    init {
        val required = spec.requiredTier
        val requiredBrand = required.brand ?: PlanBrand.PRO
        val requiredTierLabel = required.badgeLabel.orEmpty()
        val rankTitle = context.getString(spec.titleRes)

        background = GradientDrawable().apply {
            val r = context.dpF(28f)
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            setColor(sheetBg)
        }

        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(24), context.dp(10), context.dp(24), context.dp(20))
        }
        val scroll = ScrollView(context).apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(
                column,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        addView(
            scroll,
            LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        // 顶部拖拽条
        column.addView(
            View(context).apply {
                background = shape(context.dpF(2f), v3.cardHairline)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(context.dp(34), context.dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = context.dp(10)
            },
        )

        // 顶行：异形图标块 + 本榜最低档位说明胶囊 + 48dp 关闭按钮
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val iconFill = requiredBrand.withAlpha(if (v3.isDark) 0.22f else 0.13f)
        val iconCompositeBg = ColorUtils.compositeColors(iconFill, sheetBg)
        headerRow.addView(
            context.iconTile(
                icon = R.drawable.baseline_auto_awesome_24,
                size = 40,
                tint = brandContrastText(requiredBrand, iconCompositeBg, v3.isDark),
                fill = iconFill,
            ),
            LinearLayout.LayoutParams(context.dp(40), context.dp(40)),
        )
        val isTopicTrigger = trigger == RankUpgradeSheet.Trigger.TOPIC_ACTION
        val requiredPillRes = if (isTopicTrigger) {
            R.string.rank_gate_sheet_required_pill_topic
        } else {
            R.string.rank_gate_sheet_required_pill
        }
        val requiredPillFill = requiredBrand.tonalBadgeFill(v3.isDark)
        val requiredPillBg = ColorUtils.compositeColors(requiredPillFill, sheetBg)
        headerRow.addView(
            TextView(context).apply {
                tag = TAG_REQUIRED_PILL
                text = context.getString(requiredPillRes, requiredTierLabel)
                typeface = context.v3Font(700)
                textSize = 11.5f
                letterSpacing = 0.04f
                setTextColor(brandContrastText(requiredBrand, requiredPillBg, v3.isDark))
                setPadding(context.dp(10), context.dp(4), context.dp(10), context.dp(4))
                background = shape(
                    radiusPx = 999f,
                    fill = requiredPillFill,
                    stroke = requiredBrand.tonalBadgeStroke(v3.isDark),
                    strokePx = context.hairlinePx(),
                )
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = context.dp(10)
            },
        )
        headerRow.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        headerRow.addView(
            IconButton(
                context = context,
                drawable = R.drawable.ic_close_black_24dp,
                description = context.getString(R.string.rank_gate_sheet_close),
                tint = context.color(R.color.v3_text_2),
            ).apply {
                setOnClickListener { onClose() }
            },
            LinearLayout.LayoutParams(context.dp(48), context.dp(48)),
        )
        column.addView(
            headerRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        // 标题
        val titleText = when (trigger) {
            RankUpgradeSheet.Trigger.PICKER ->
                context.getString(R.string.rank_gate_sheet_title_picker, requiredTierLabel)
            RankUpgradeSheet.Trigger.TOPIC_ACTION ->
                context.getString(R.string.rank_gate_sheet_title_topic, requiredTierLabel)
            RankUpgradeSheet.Trigger.PAGINATION ->
                context.getString(R.string.rank_gate_sheet_title_pagination, rankTitle)
        }
        column.addView(
            context.label(titleText, size = 21f, weight = 700, color = context.color(R.color.v3_text_1)).apply {
                tag = TAG_TITLE
                lineHeightRatio(1.3f)
                ViewCompat.setAccessibilityHeading(this, true)
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = context.dp(10)
            },
        )

        // 当前状态说明（标签专题页本身无首屏预览，不误报「前 N 项预览」）
        val statusText = when {
            isGuest && isTopicTrigger ->
                context.getString(R.string.rank_gate_sheet_status_guest_topic, requiredTierLabel)
            isGuest -> context.getString(R.string.rank_gate_sheet_status_guest, previewCount)
            currentTier == MembershipTier.PRO && required == MembershipTier.MAX ->
                context.getString(R.string.rank_gate_sheet_status_pro_to_max)
            isTopicTrigger ->
                context.getString(R.string.rank_gate_sheet_status_free_topic, requiredTierLabel)
            else -> context.getString(R.string.rank_gate_sheet_status_free, previewCount)
        }
        column.addView(
            context.label(statusText, size = 13f, weight = 400, color = context.color(R.color.v3_text_2)).apply {
                tag = TAG_STATUS
                lineHeightRatio(1.5f)
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = context.dp(4)
            },
        )

        // PRO / MAX 方案选择区（正常屏并排双列，超窄屏或大字号自动改为竖排防止文字挤压）
        val stackPlanCards = shouldStackPlanCards(
            screenWidthDp = context.resources.configuration.screenWidthDp,
            fontScale = context.resources.configuration.fontScale,
        )
        val planRow = LinearLayout(context).apply {
            tag = TAG_PLAN_CONTAINER
            orientation = if (stackPlanCards) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            isBaselineAligned = false
        }
        proCard = buildPlanCard(MembershipTier.PRO, required, TAG_PLAN_PRO)
        maxCard = buildPlanCard(MembershipTier.MAX, required, TAG_PLAN_MAX)
        if (stackPlanCards) {
            planRow.addView(
                proCard.root,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            planRow.addView(
                maxCard.root,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = context.dp(10)
                },
            )
        } else {
            planRow.addView(
                proCard.root,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f),
            )
            planRow.addView(
                maxCard.root,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    marginStart = context.dp(10)
                },
            )
        }
        column.addView(
            planRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = context.dp(14)
            },
        )

        // 22dp 权益对比卡：固定 4 行槽位，切换 PRO / MAX 时原地更新，零跳动、边界一目了然
        val perksCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = context.card(22)
            setPadding(context.dp(16), context.dp(14), context.dp(16), context.dp(14))
        }
        currentRankRow = buildPerkRow(TAG_PERK_CURRENT)
        quotaRow = buildPerkRow(TAG_PERK_QUOTA)
        proRanksRow = buildPerkRow(TAG_PERK_PRO_RANKS)
        exclusionDivider = View(context).apply {
            tag = TAG_EXCLUSION_DIVIDER
            setBackgroundColor(v3.cardHairline)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        maxRanksRow = buildPerkRow(TAG_PERK_MAX_RANKS)

        perksCard.addView(
            currentRankRow.root,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        perksCard.addView(
            quotaRow.root,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = context.dp(10)
            },
        )
        perksCard.addView(
            proRanksRow.root,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = context.dp(10)
            },
        )
        perksCard.addView(
            exclusionDivider,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.hairlinePx()).apply {
                topMargin = context.dp(5)
                bottomMargin = context.dp(5)
            },
        )
        perksCard.addView(
            maxRanksRow.root,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        column.addView(
            perksCard,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = context.dp(12)
            },
        )

        // 唯一实色主操作：跟随当前选中方案（PRO 蓝 / MAX 金）
        primaryCta = context.label("", size = 15f, weight = 700, color = Color.WHITE).apply {
            tag = TAG_PRIMARY_CTA
            gravity = Gravity.CENTER
            minHeight = context.dp(52)
            setPadding(context.dp(20), context.dp(14), context.dp(20), context.dp(14))
            isClickable = true
            isFocusable = true
            pressScale()
        }
        column.addView(
            primaryCta,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = context.dp(16)
            },
        )

        // 可选静默次操作：推介计划免费体验卡（仅在服务端开启推介活动时出现）
        if (referralAvailable) {
            val secondaryCta = context.label(
                context.getString(R.string.rank_gate_sheet_cta_referral),
                size = 13.5f,
                weight = 600,
                color = v3.textAccent,
            ).apply {
                tag = TAG_REFERRAL_CTA
                gravity = Gravity.CENTER
                minHeight = context.dp(48)
                setPadding(context.dp(16), context.dp(10), context.dp(16), context.dp(10))
                background = context.ripple(null, shape(999f, Color.WHITE))
                isClickable = true
                isFocusable = true
                setOnClickListener { onOpenReferral() }
            }
            column.addView(
                secondaryCta,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = context.dp(4)
                },
            )
        }

        applySelection(selectedTier)
    }

    private fun buildPlanCard(
        tier: MembershipTier,
        requiredTier: MembershipTier,
        tag: String,
    ): PlanCardHolder {
        val selectable = isRankUpgradeTierSelectable(tier, currentTier)
        val owned = currentTier == tier
        val tierLabel = tier.badgeLabel.orEmpty()
        val priceText = context.getString(R.string.nana7mi_usage_plan_price, tierPriceAmount(tier))
        val periodText = context.getString(R.string.nana7mi_usage_plan_period)
        val summaryText = context.getString(
            if (tier == MembershipTier.MAX) {
                R.string.rank_gate_sheet_plan_summary_max
            } else {
                R.string.rank_gate_sheet_plan_summary_pro
            },
        )
        val tagStyle = planCardTagStyle(tier, requiredTier, currentTier)
        val tagText = context.getString(tagStyle.textRes)

        val tierPill = TextView(context).apply {
            text = tierLabel
            typeface = context.v3Font(700)
            textSize = 11f
            letterSpacing = 0.08f
            isAllCaps = true
            includeFontPadding = false
            setPadding(context.dp(9), context.dp(3), context.dp(9), context.dp(3))
        }
        val indicator = PlanSelectionIndicatorView(context).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                tierPill,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
            addView(indicator, LinearLayout.LayoutParams(context.dp(20), context.dp(20)))
        }

        val priceView = context.label(priceText, size = 20f, weight = 700, color = context.color(R.color.v3_text_1)).apply {
            fontFeatureSettings = "tnum"
        }
        val periodView = context.label(periodText, size = 12f, weight = 500, color = context.color(R.color.v3_text_2))
        val priceRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = true
            gravity = Gravity.BOTTOM
            addView(
                priceView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                periodView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginStart = context.dp(3)
                },
            )
        }

        val summaryView = context.label(summaryText, size = 12f, weight = 400, color = context.color(R.color.v3_text_2)).apply {
            lineHeightRatio(1.35f)
        }

        val statusTag = context.label(tagText, size = 11f, weight = 600, color = context.color(R.color.v3_text_2)).apply {
            setPadding(context.dp(8), context.dp(3), context.dp(8), context.dp(3))
        }

        val root = LinearLayout(context).apply {
            this.tag = tag
            orientation = LinearLayout.VERTICAL
            minimumHeight = context.dp(48)
            setPadding(context.dp(13), context.dp(13), context.dp(13), context.dp(13))
            isClickable = selectable
            isFocusable = true
            isEnabled = selectable
            contentDescription = "$tierLabel, $priceText $periodText, $summaryText, $tagText"

            addView(
                topRow,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                priceRow,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = context.dp(10)
                },
            )
            addView(
                summaryView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = context.dp(4)
                },
            )
            // 弹簧垫片把状态胶囊对齐到底部，确保双列文字折行不一致时两张卡依然工整对齐
            addView(View(context), LinearLayout.LayoutParams(1, context.dp(8), 1f))
            addView(
                statusTag,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )

            if (selectable) {
                pressScale(0.97f)
                setOnClickListener { selectTier(tier) }
            }

            ViewCompat.setAccessibilityDelegate(
                this,
                object : AccessibilityDelegateCompat() {
                    override fun onInitializeAccessibilityNodeInfo(
                        host: View,
                        info: AccessibilityNodeInfoCompat,
                    ) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        if (selectable) {
                            info.className = RadioButton::class.java.name
                            info.isCheckable = true
                            info.isChecked = host.isSelected
                        } else {
                            info.isCheckable = false
                        }
                    }
                }
            )
        }

        return PlanCardHolder(
            brand = tier.brand ?: PlanBrand.PRO,
            selectable = selectable,
            owned = owned,
            tagStyle = tagStyle,
            root = root,
            tierPill = tierPill,
            indicator = indicator,
            priceView = priceView,
            summaryView = summaryView,
            statusTag = statusTag,
        )
    }

    private fun buildPerkRow(tag: String): PerkRowHolder {
        val symbolView = context.label("", size = 14f, weight = 700, color = context.color(R.color.v3_text_2)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val textView = context.label("", size = 13.5f, weight = 400, color = context.color(R.color.v3_text_1)).apply {
            lineHeightRatio(1.45f)
        }
        val root = LinearLayout(context).apply {
            this.tag = tag
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            addView(
                symbolView,
                LinearLayout.LayoutParams(context.dp(18), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = context.dp(8)
                },
            )
            addView(
                textView,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
        }
        return PerkRowHolder(root = root, symbolView = symbolView, textView = textView)
    }

    fun selectTier(tier: MembershipTier) {
        if (!isRankUpgradeTierSelectable(tier, currentTier)) return
        if (selectedTier == tier) return
        selectedTier = tier
        onSelectionChanged(tier)
        applySelection(tier)
    }

    private fun applySelection(activeTier: MembershipTier) {
        val activeBrand = activeTier.brand ?: PlanBrand.PRO
        val rankTitle = context.getString(spec.titleRes)

        updatePlanCard(proCard, selected = activeTier == MembershipTier.PRO)
        updatePlanCard(maxCard, selected = activeTier == MembershipTier.MAX)

        val checkGlyph = context.getString(R.string.nana7mi_usage_plan_feature_check)
        val activeAccentOnCard = brandContrastText(activeBrand, v3.cardFill, v3.isDark)
        val maxAccentOnCard = brandContrastText(PlanBrand.MAX, v3.cardFill, v3.isDark)
        val textPrimary = context.color(R.color.v3_text_1)
        val textSecondary = context.color(R.color.v3_text_2)

        // 第 1 行：当前榜单 / 标签专题权益（若在 MAX 项下点了 PRO 对比，明确提示 PRO 不含此项）
        val isTopicTrigger = trigger == RankUpgradeSheet.Trigger.TOPIC_ACTION
        val currentBenefitRes = if (isTopicTrigger) {
            R.string.rank_gate_sheet_perk_topic_benefit
        } else {
            spec.benefitLineRes
        }
        val currentItemTitle = if (isTopicTrigger) {
            context.getString(R.string.rank_gate_sheet_topic_name)
        } else {
            rankTitle
        }
        if (activeTier.satisfies(spec.requiredTier)) {
            currentRankRow.bind(
                symbol = checkGlyph,
                symbolColor = activeAccentOnCard,
                text = context.getString(currentBenefitRes),
                textColor = textPrimary,
                weight = 400,
            )
        } else {
            currentRankRow.bind(
                symbol = EXCLUDE_GLYPH,
                symbolColor = maxAccentOnCard,
                text = context.getString(R.string.rank_gate_sheet_perk_current_excluded, currentItemTitle),
                textColor = maxAccentOnCard,
                weight = 600,
            )
        }

        // 第 2 行：搜索热度排序 & 云翻译倍率对比
        quotaRow.bind(
            symbol = checkGlyph,
            symbolColor = activeAccentOnCard,
            text = context.getString(
                if (activeTier == MembershipTier.MAX) {
                    R.string.rank_gate_sheet_perk_quota_max
                } else {
                    R.string.rank_gate_sheet_perk_quota_pro
                },
            ),
            textColor = textPrimary,
            weight = 400,
        )

        // 第 3 行：PRO 6 项榜单（PRO 与 MAX 均包含）
        proRanksRow.bind(
            symbol = checkGlyph,
            symbolColor = activeAccentOnCard,
            text = context.getString(R.string.rank_gate_sheet_perk_ranks_pro),
            textColor = textPrimary,
            weight = 400,
        )

        // 第 4 行：MAX 8 项深度榜单及题材作者、精选更新（选中 PRO 时以分割线 + 灰态 × 明确标注不含；选中 MAX 时点亮为金色 ✓）
        if (activeTier == MembershipTier.MAX) {
            exclusionDivider.alpha = 0f
            maxRanksRow.bind(
                symbol = checkGlyph,
                symbolColor = maxAccentOnCard,
                text = context.getString(R.string.rank_gate_sheet_perk_ranks_max),
                textColor = textPrimary,
                weight = 400,
            )
        } else {
            exclusionDivider.alpha = 1f
            maxRanksRow.bind(
                symbol = EXCLUDE_GLYPH,
                symbolColor = textSecondary,
                text = context.getString(R.string.rank_gate_sheet_perk_ranks_max_excluded),
                textColor = textSecondary,
                weight = 400,
            )
        }

        // 唯一实色主操作：文案、价格与品牌色随选中档位同步
        val tierLabel = activeTier.badgeLabel.orEmpty()
        val actionLabel = context.getString(
            if (currentTier == MembershipTier.PRO && activeTier == MembershipTier.MAX) {
                R.string.rank_gate_sheet_cta_upgrade
            } else {
                R.string.rank_gate_sheet_cta_unlock
            },
            tierLabel,
        )
        val priceText = context.getString(R.string.nana7mi_usage_plan_price, tierPriceAmount(activeTier))
        val periodText = context.getString(R.string.nana7mi_usage_plan_period)
        primaryCta.apply {
            text = context.getString(
                R.string.rank_gate_sheet_cta_with_price,
                actionLabel,
                priceText,
                periodText,
            )
            val fill = shape(999f, activeBrand.solidFill)
            val mask = shape(999f, Color.WHITE)
            background = RippleDrawable(
                ColorStateList.valueOf(ColorUtils.setAlphaComponent(activeBrand.base, 56)),
                fill,
                mask,
            )
            setOnClickListener { onCheckout(activeTier) }
        }
    }

    private fun updatePlanCard(holder: PlanCardHolder, selected: Boolean) {
        val brand = holder.brand
        val radius = context.dpF(20f)
        val cardFill = if (selected) {
            ColorUtils.compositeColors(brand.withAlpha(if (v3.isDark) 0.18f else 0.08f), v3.cardFill)
        } else {
            v3.cardFill
        }
        val strokeColor = if (selected) {
            brandContrastText(brand, sheetBg, v3.isDark)
        } else {
            v3.cardHairline
        }
        val strokeWidth = if (selected) context.dp(2) else context.hairlinePx()
        val cardDrawable = shape(radius, cardFill, strokeColor, strokeWidth)

        holder.root.isSelected = selected
        holder.root.background = if (holder.selectable) {
            RippleDrawable(
                ColorStateList.valueOf(brand.withAlpha(if (selected) 0.16f else 0.12f)),
                cardDrawable,
                shape(radius, Color.WHITE),
            )
        } else {
            cardDrawable
        }

        // 档位小牌：选中实心品牌底白字，未选中浅底描边品牌字
        if (selected) {
            holder.tierPill.setTextColor(Color.WHITE)
            holder.tierPill.background = shape(999f, brand.solidFill)
        } else {
            val pillFill = brand.tonalBadgeFill(v3.isDark)
            val pillComposite = ColorUtils.compositeColors(pillFill, cardFill)
            holder.tierPill.setTextColor(brandContrastText(brand, pillComposite, v3.isDark))
            holder.tierPill.background = shape(
                radiusPx = 999f,
                fill = pillFill,
                stroke = brand.tonalBadgeStroke(v3.isDark),
                strokePx = context.hairlinePx(),
            )
        }

        // 右上单选指示圆
        val indicatorMode = when {
            holder.owned -> PlanSelectionIndicatorView.Mode.OWNED
            selected -> PlanSelectionIndicatorView.Mode.SELECTED
            else -> PlanSelectionIndicatorView.Mode.UNSELECTED
        }
        val ringColor = ColorUtils.setAlphaComponent(context.color(R.color.v3_text_2), 115)
        val ownedFill = brand.tonalBadgeFill(v3.isDark)
        val ownedComposite = ColorUtils.compositeColors(ownedFill, cardFill)
        holder.indicator.configure(
            mode = indicatorMode,
            selectedFill = brand.solidFill,
            unselectedStroke = ringColor,
            ownedFill = ownedFill,
            ownedStroke = brand.tonalBadgeStroke(v3.isDark),
            ownedCheck = brandContrastText(brand, ownedComposite, v3.isDark),
        )

        // 价格与摘要色阶
        holder.priceView.setTextColor(
            if (selected) brandContrastText(brand, cardFill, v3.isDark) else context.color(R.color.v3_text_1),
        )
        holder.summaryView.setTextColor(
            context.color(if (selected) R.color.v3_text_1 else R.color.v3_text_2),
        )
        holder.summaryView.typeface = context.v3Font(if (selected) 500 else 400)

        // 底部状态标签（可解锁本榜 / 含全部榜单 / 不含本榜 / 当前方案）
        when (holder.tagStyle.tone) {
            TagTone.BRAND -> {
                val fill = brand.withAlpha(if (v3.isDark) 0.22f else 0.12f)
                val composite = ColorUtils.compositeColors(fill, cardFill)
                holder.statusTag.setTextColor(brandContrastText(brand, composite, v3.isDark))
                holder.statusTag.background = shape(999f, fill)
            }
            TagTone.MUTED_EXCLUDED -> {
                val surfaceFill = context.color(R.color.v3_surface_2)
                val mutedInk = ColorUtils.setAlphaComponent(
                    context.color(R.color.v3_text_1),
                    if (v3.isDark) 210 else 195,
                )
                holder.statusTag.setTextColor(mutedInk)
                holder.statusTag.background = shape(999f, surfaceFill, v3.cardHairline, context.hairlinePx())
            }
        }
    }

    private enum class TagTone {
        BRAND,
        MUTED_EXCLUDED,
    }

    private data class PlanTagStyle(
        val textRes: Int,
        val tone: TagTone,
    )

    private fun planCardTagStyle(
        tier: MembershipTier,
        requiredTier: MembershipTier,
        currentTier: MembershipTier,
    ): PlanTagStyle {
        val isTopic = trigger == RankUpgradeSheet.Trigger.TOPIC_ACTION
        return when {
            currentTier == tier -> PlanTagStyle(R.string.nana7mi_usage_plan_current, TagTone.BRAND)
            tier == MembershipTier.PRO && requiredTier == MembershipTier.MAX -> PlanTagStyle(
                if (isTopic) R.string.rank_gate_sheet_plan_tag_excludes_topic else R.string.rank_gate_sheet_plan_tag_excludes_this,
                TagTone.MUTED_EXCLUDED,
            )
            tier == MembershipTier.MAX && requiredTier == MembershipTier.PRO ->
                PlanTagStyle(R.string.rank_gate_sheet_plan_tag_all_ranks, TagTone.BRAND)
            else -> PlanTagStyle(
                if (isTopic) R.string.rank_gate_sheet_plan_tag_unlocks_topic else R.string.rank_gate_sheet_plan_tag_unlocks_this,
                TagTone.BRAND,
            )
        }
    }

    private class PlanCardHolder(
        val brand: PlanBrand,
        val selectable: Boolean,
        val owned: Boolean,
        val tagStyle: PlanTagStyle,
        val root: LinearLayout,
        val tierPill: TextView,
        val indicator: PlanSelectionIndicatorView,
        val priceView: TextView,
        val summaryView: TextView,
        val statusTag: TextView,
    )

    private class PerkRowHolder(
        val root: LinearLayout,
        val symbolView: TextView,
        val textView: TextView,
    ) {
        fun bind(
            symbol: String,
            @ColorInt symbolColor: Int,
            text: String,
            @ColorInt textColor: Int,
            weight: Int,
        ) {
            symbolView.text = symbol
            symbolView.setTextColor(symbolColor)
            textView.text = text
            textView.setTextColor(textColor)
            textView.typeface = textView.context.v3Font(weight)
        }
    }

    companion object {
        private const val EXCLUDE_GLYPH = "×"

        internal const val TAG_REQUIRED_PILL = "rank_upgrade_required_pill"
        internal const val TAG_TITLE = "rank_upgrade_title"
        internal const val TAG_STATUS = "rank_upgrade_status"
        internal const val TAG_PLAN_CONTAINER = "rank_upgrade_plan_container"
        internal const val TAG_PLAN_PRO = "rank_upgrade_plan_pro"
        internal const val TAG_PLAN_MAX = "rank_upgrade_plan_max"
        internal const val TAG_PERK_CURRENT = "rank_upgrade_perk_current"
        internal const val TAG_PERK_QUOTA = "rank_upgrade_perk_quota"
        internal const val TAG_PERK_PRO_RANKS = "rank_upgrade_perk_pro_ranks"
        internal const val TAG_PERK_MAX_RANKS = "rank_upgrade_perk_max_ranks"
        internal const val TAG_EXCLUSION_DIVIDER = "rank_upgrade_exclusion_divider"
        internal const val TAG_PRIMARY_CTA = "rank_upgrade_primary_cta"
        internal const val TAG_REFERRAL_CTA = "rank_upgrade_referral_cta"
    }
}

/**
 * 20dp 圆形单选指示器：对齐 `IllustListLayoutPicker` 与广场举报行（未选空心环、选中实心圆+白勾、已拥有浅底勾）。
 */
private class PlanSelectionIndicatorView(context: Context) : View(context) {

    enum class Mode {
        SELECTED,
        UNSELECTED,
        OWNED,
    }

    private var mode: Mode = Mode.UNSELECTED
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dpF(1.5f)
    }
    private val checkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dpF(1.9f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val checkPath = Path()

    @ColorInt private var selectedFill: Int = Color.TRANSPARENT

    @ColorInt private var unselectedStroke: Int = Color.TRANSPARENT

    @ColorInt private var ownedFill: Int = Color.TRANSPARENT

    @ColorInt private var ownedStroke: Int = Color.TRANSPARENT

    @ColorInt private var ownedCheck: Int = Color.TRANSPARENT

    fun configure(
        mode: Mode,
        @ColorInt selectedFill: Int,
        @ColorInt unselectedStroke: Int,
        @ColorInt ownedFill: Int,
        @ColorInt ownedStroke: Int,
        @ColorInt ownedCheck: Int,
    ) {
        this.mode = mode
        this.selectedFill = selectedFill
        this.unselectedStroke = unselectedStroke
        this.ownedFill = ownedFill
        this.ownedStroke = ownedStroke
        this.ownedCheck = ownedCheck
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val size = minOf(w, h).toFloat()
        val cx = w / 2f
        val cy = h / 2f
        checkPath.reset()
        checkPath.moveTo(cx - size * 0.22f, cy + size * 0.01f)
        checkPath.lineTo(cx - size * 0.05f, cy + size * 0.17f)
        checkPath.lineTo(cx + size * 0.24f, cy - size * 0.15f)
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val radius = minOf(width, height) / 2f
        when (mode) {
            Mode.SELECTED -> {
                fillPaint.color = selectedFill
                canvas.drawCircle(cx, cy, radius, fillPaint)
                checkPaint.color = Color.WHITE
                canvas.drawPath(checkPath, checkPaint)
            }
            Mode.UNSELECTED -> {
                strokePaint.strokeWidth = context.dpF(1.5f)
                strokePaint.color = unselectedStroke
                canvas.drawCircle(cx, cy, radius - strokePaint.strokeWidth / 2f, strokePaint)
            }
            Mode.OWNED -> {
                fillPaint.color = ownedFill
                canvas.drawCircle(cx, cy, radius, fillPaint)
                strokePaint.strokeWidth = context.dpF(1f)
                strokePaint.color = ownedStroke
                canvas.drawCircle(cx, cy, radius - strokePaint.strokeWidth / 2f, strokePaint)
                checkPaint.color = ownedCheck
                canvas.drawPath(checkPath, checkPaint)
            }
        }
    }
}

/**
 * 计算弹窗当前应落定的选中方案：
 * - 若用户已拥有 PRO，仅剩 MAX 可升级，强制锁定 MAX（与用量页禁止降级逻辑一致）；
 * - 否则优先保留用户手动切换过的有效方案（如旋转屏恢复），首次打开默认落在本榜最低所需档位。
 */
internal fun resolveRankUpgradeSelectedTier(
    currentTier: MembershipTier,
    requiredTier: MembershipTier,
    preferredTier: MembershipTier? = null,
): MembershipTier {
    if (currentTier.satisfies(MembershipTier.PRO)) return MembershipTier.MAX
    if (preferredTier == MembershipTier.PRO || preferredTier == MembershipTier.MAX) {
        return preferredTier
    }
    return if (requiredTier == MembershipTier.MAX) MembershipTier.MAX else MembershipTier.PRO
}

/** 某档方案在当前订阅状态下是否允许作为可选购买/升级目标。 */
internal fun isRankUpgradeTierSelectable(
    tier: MembershipTier,
    currentTier: MembershipTier,
): Boolean = when (tier) {
    MembershipTier.PRO -> !currentTier.satisfies(MembershipTier.PRO)
    MembershipTier.MAX -> !currentTier.satisfies(MembershipTier.MAX)
    MembershipTier.FREE -> false
}

/**
 * 与 `Nana7miUsageFragment.PLANS` 保持同源的价格数值字符串（爱发电页面显示 9.9 / 19.9）。
 */
internal fun tierPriceAmount(tier: MembershipTier): String = when (tier) {
    MembershipTier.MAX -> "19.9"
    else -> "9.9"
}

/** 超窄屏或系统大字号下将双列方案卡切为竖排，避免价格与摘要被挤成竖条。 */
internal fun shouldStackPlanCards(screenWidthDp: Int, fontScale: Float): Boolean =
    fontScale >= 1.25f || screenWidthDp in 1 until 350

/**
 * 校验品牌强调色在实际合成背景上的 WCAG AA 对比度（≥ 4.5:1），不足时沿同色相微调明度。
 */
@ColorInt
internal fun brandContrastText(
    brand: PlanBrand,
    @ColorInt background: Int,
    isDark: Boolean,
): Int {
    val opaqueBg = ColorUtils.setAlphaComponent(background, 255)
    var candidate = brand.text(isDark)
    if (ColorUtils.calculateContrast(candidate, opaqueBg) >= 4.5) return candidate
    val hsl = FloatArray(3)
    ColorUtils.colorToHSL(candidate, hsl)
    val step = if (isDark) 0.02f else -0.02f
    repeat(40) {
        hsl[2] = (hsl[2] + step).coerceIn(0f, 1f)
        candidate = ColorUtils.HSLToColor(hsl)
        if (ColorUtils.calculateContrast(candidate, opaqueBg) >= 4.5) return candidate
    }
    return candidate
}

/**
 * 统一挂载到宿主 Activity 的 [FragmentManager]：
 * 父页面（筛选条）与子页签（Feed 底部升级卡）共用同一 TAG 去重，避免连点弹出双层 Sheet。
 */
internal fun Fragment.showRankUpgradeSheet(
    route: TemplateRoute,
    trigger: RankUpgradeSheet.Trigger = RankUpgradeSheet.Trigger.PAGINATION,
    previewCount: Int = 0,
): Boolean {
    val fm = activity?.supportFragmentManager ?: childFragmentManager
    return RankUpgradeSheet.show(fm, route, trigger, previewCount)
}
