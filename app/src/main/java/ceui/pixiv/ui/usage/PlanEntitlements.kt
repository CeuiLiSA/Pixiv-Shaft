package ceui.pixiv.ui.usage

import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ceui.lisa.BuildConfig
import ceui.pixiv.config.RemoteAppConfig
import ceui.pixiv.shaftapi.Nana7miPlan
import ceui.pixiv.shaftapi.PLAN_FREE
import ceui.pixiv.shaftapi.PLAN_MAX
import ceui.pixiv.shaftapi.PLAN_PRO
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 订阅档位模型（Free < Pro < Max）。
 *
 * 权限判定以服务端 `owned`（真实购买/体验卡激活）+ 未过期为准，与侧边栏徽章、用量页高亮保持同一真相：
 * 试运营期间服务端可能将计量下限 `key` 抬高到 `max`，但未付费用户的 `owned` 仍为 `free`。
 */
enum class MembershipTier(
    val level: Int,
    val planKey: String,
    val badgeLabel: String?,
) {
    FREE(level = 0, planKey = PLAN_FREE, badgeLabel = null),
    PRO(level = 1, planKey = PLAN_PRO, badgeLabel = "PRO"),
    MAX(level = 2, planKey = PLAN_MAX, badgeLabel = "MAX"),
    ;

    fun satisfies(required: MembershipTier): Boolean = level >= required.level

    val brand: PlanBrand?
        get() = when (this) {
            FREE -> null
            PRO -> PlanBrand.PRO
            MAX -> PlanBrand.MAX
        }

    companion object {
        @JvmStatic
        fun fromPlanKey(key: String?): MembershipTier = when (key) {
            PLAN_MAX -> MAX
            PLAN_PRO -> PRO
            else -> FREE
        }
    }
}

/**
 * PRO / MAX 的固定品牌色（与爱发电订阅封面、用量页卡片一致，不随宿主主题色变化）。
 *
 * 角色分工：
 * - [a1] 亮调：深色主题下的文字与浅色角标文字；
 * - [tint] 封面中间调：卡片浅底/描边派生基准；
 * - [solidFill] 实心按钮/胶囊底：与纯白文字在日夜双模下均满足 ≥ 4.5:1 WCAG AA 对比度；
 * - [base] 封面深底：用于实心按钮水波纹派生。
 */
data class PlanBrand(
    @param:ColorInt @get:ColorInt val a1: Int,
    @param:ColorInt @get:ColorInt val tint: Int,
    @param:ColorInt @get:ColorInt val solidFill: Int,
    @param:ColorInt @get:ColorInt val base: Int,
) {
    /** 文本强调色：深色主题取亮调，浅色主题取满足 ≥ 4.5:1 对比度的实心深调。 */
    @ColorInt
    fun text(isDark: Boolean): Int = if (isDark) a1 else solidFill

    @ColorInt
    fun withAlpha(fraction: Float): Int =
        ColorUtils.setAlphaComponent(tint, (255 * fraction).toInt().coerceIn(0, 255))

    @ColorInt
    fun tonalBadgeFill(isDark: Boolean): Int = withAlpha(if (isDark) 0.24f else 0.14f)

    @ColorInt
    fun tonalBadgeStroke(isDark: Boolean): Int = withAlpha(if (isDark) 0.42f else 0.30f)

    companion object {
        @JvmField
        val PRO = PlanBrand(
            a1 = 0xFF5BB0FF.toInt(),
            tint = 0xFF2E7BD6.toInt(),
            solidFill = 0xFF256CC2.toInt(),
            base = 0xFF0B1526.toInt(),
        )

        @JvmField
        val MAX = PlanBrand(
            a1 = 0xFFFFC85C.toInt(),
            tint = 0xFFC77A16.toInt(),
            solidFill = 0xFFA66006.toInt(),
            base = 0xFF150E04.toInt(),
        )
    }
}

/**
 * 将服务端 [Nana7miPlan] 映射为当前生效的 [MembershipTier]。
 *
 * 即使进程跨到期时刻仍存活，每次读取仍按 [nowMs] 校验 [Nana7miPlan.ownedExpiresAt]，
 * 避免过期权益在内存中滞留。
 */
fun Nana7miPlan?.effectiveOwnedTier(nowMs: Long = System.currentTimeMillis()): MembershipTier {
    if (this == null) return MembershipTier.FREE
    val expiresAt = ownedExpiresAt
    if (expiresAt != null && expiresAt <= nowMs) return MembershipTier.FREE
    return MembershipTier.fromPlanKey(owned)
}

/**
 * 权益与门控快照：同时承载当前档位与远端急停开关，任一变化都会驱动 UI 原地刷新。
 */
data class EntitlementSnapshot(
    val tier: MembershipTier,
    val rankGateEnabled: Boolean,
) {
    fun hasRankAccess(required: MembershipTier): Boolean {
        if (required == MembershipTier.FREE || !rankGateEnabled) return true
        return tier.satisfies(required)
    }
}

/**
 * 进程级权益单一真源（纯 [StateFlow]，无 LiveData）。
 *
 * 订阅 [RemoteAppConfig] 的档位更新通知：冷启动 `/v1/config`、借号用量页下单到账、
 * 推介计划激活体验卡、账号切换都会即时推进 [snapshot]，已打开的榜单页与发现页无需重启即可原地解锁。
 */
@Singleton
class PlanEntitlements internal constructor(
    private val remoteAppConfig: RemoteAppConfig,
    private val isLite: Boolean,
    private val clock: () -> Long,
) {
    @Inject
    constructor(remoteAppConfig: RemoteAppConfig) : this(
        remoteAppConfig = remoteAppConfig,
        isLite = BuildConfig.IS_LITE,
        clock = System::currentTimeMillis,
    )

    private val _snapshot = MutableStateFlow(
        resolveSnapshot(remoteAppConfig.nana7miPlan, remoteAppConfig.rankGateEnabled),
    )
    val snapshot: StateFlow<EntitlementSnapshot> = _snapshot.asStateFlow()

    init {
        remoteAppConfig.addPlanListener { plan, rankGateEnabled ->
            _snapshot.value = resolveSnapshot(plan, rankGateEnabled)
        }
    }

    /** 同步读取当前生效快照；顺带触发 [RemoteAppConfig] 切号后的按需刷新并校验实时过期。 */
    fun currentSnapshot(): EntitlementSnapshot {
        val resolved = resolveSnapshot(remoteAppConfig.nana7miPlan, remoteAppConfig.rankGateEnabled)
        if (_snapshot.value != resolved) {
            _snapshot.value = resolved
        }
        return resolved
    }

    fun currentTier(): MembershipTier = currentSnapshot().tier

    val isRankGateEnabled: Boolean
        get() = currentSnapshot().rankGateEnabled

    /** 当前用户是否已解锁 [required] 档位。免费项、Lite 渠道与远端关停时恒返回 true。 */
    fun hasAccess(required: MembershipTier): Boolean = currentSnapshot().hasRankAccess(required)

    /** 是否应展示「推介计划免费领体验卡」次操作入口。 */
    val referralAvailable: Boolean
        get() = !isLite && remoteAppConfig.referralEnabled

    /** Java Fragment 友好的生命周期感知订阅入口（对齐 `DiscoverViewModel.observeShelves`）。 */
    fun observeSnapshot(owner: LifecycleOwner, onChanged: (EntitlementSnapshot) -> Unit) {
        var last: EntitlementSnapshot? = null
        owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                // 回到前台先用实时时钟校一遍到期态，避免跨到期日返回页面时拿到过期快照。
                currentSnapshot()
                snapshot.collect { current ->
                    if (current != last) {
                        last = current
                        onChanged(current)
                    }
                }
            }
        }
    }

    private fun resolveSnapshot(plan: Nana7miPlan?, rankGateEnabled: Boolean): EntitlementSnapshot {
        if (isLite) return EntitlementSnapshot(MembershipTier.FREE, rankGateEnabled = false)
        return EntitlementSnapshot(
            tier = plan.effectiveOwnedTier(clock()),
            rankGateEnabled = rankGateEnabled,
        )
    }
}
