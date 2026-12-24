package ceui.pixiv.download

import android.content.Context
import ceui.lisa.BuildConfig
import ceui.pixiv.ui.usage.MembershipTier
import ceui.pixiv.ui.usage.PlanEntitlements
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent

/** 单条同时下载并发档位定义。 */
data class DownloadConcurrencyOption(
    val count: Int,
    val requiredTier: MembershipTier,
)

/**
 * 同时下载并发数档位与会员权限单一真源（无状态纯规则）。
 *
 * 档位约定：
 * - 免费版（及 Lite 渠道）：1（串行 · 默认）、2、3；
 * - PRO：额外解锁 8；
 * - MAX：额外解锁 16（含 PRO 的 8）。
 *
 * 历史版本遗留值（如 4 / 5 / 12 / 20 / 32）或订阅到期 / 切号后的超权配置，不在读取时
 * 破坏性覆盖用户偏好，而是在运行期与设置展示统一向下对齐到当前档位允许的最高离散选项。
 */
object DownloadConcurrencyPolicy {

    const val FREE_MAX_CONCURRENT_DOWNLOADS: Int = 3
    const val PRO_MAX_CONCURRENT_DOWNLOADS: Int = 8
    const val MAX_CONCURRENT_DOWNLOADS: Int = 16

    @JvmField
    val ALL_OPTIONS: List<DownloadConcurrencyOption> = listOf(
        DownloadConcurrencyOption(1, MembershipTier.FREE),
        DownloadConcurrencyOption(2, MembershipTier.FREE),
        DownloadConcurrencyOption(3, MembershipTier.FREE),
        DownloadConcurrencyOption(8, MembershipTier.PRO),
        DownloadConcurrencyOption(16, MembershipTier.MAX),
    )

    @JvmField
    val LITE_OPTIONS: List<DownloadConcurrencyOption> =
        ALL_OPTIONS.filter { it.requiredTier == MembershipTier.FREE }

    @JvmStatic
    @JvmOverloads
    fun options(isLite: Boolean = BuildConfig.IS_LITE): List<DownloadConcurrencyOption> =
        if (isLite) LITE_OPTIONS else ALL_OPTIONS

    @JvmStatic
    fun requiredTierFor(count: Int): MembershipTier = when {
        count <= FREE_MAX_CONCURRENT_DOWNLOADS -> MembershipTier.FREE
        count <= PRO_MAX_CONCURRENT_DOWNLOADS -> MembershipTier.PRO
        else -> MembershipTier.MAX
    }

    @JvmStatic
    @JvmOverloads
    fun isUnlocked(
        option: DownloadConcurrencyOption,
        currentTier: MembershipTier,
        isLite: Boolean = BuildConfig.IS_LITE,
    ): Boolean {
        if (option.requiredTier == MembershipTier.FREE) return true
        if (isLite) return false
        return currentTier.satisfies(option.requiredTier)
    }

    @JvmStatic
    @JvmOverloads
    fun maxAllowedFor(
        currentTier: MembershipTier,
        isLite: Boolean = BuildConfig.IS_LITE,
    ): Int {
        if (isLite) return FREE_MAX_CONCURRENT_DOWNLOADS
        return when (currentTier) {
            MembershipTier.FREE -> FREE_MAX_CONCURRENT_DOWNLOADS
            MembershipTier.PRO -> PRO_MAX_CONCURRENT_DOWNLOADS
            MembershipTier.MAX -> MAX_CONCURRENT_DOWNLOADS
        }
    }

    /**
     * 将存储中的并发配置值 [configured] 按当前会员档位 [currentTier] 规整到合法离散选项：
     * 取所有「`option.count <= configured` 且当前已解锁」里的最大值；不足 1 时退回 1。
     */
    @JvmStatic
    @JvmOverloads
    fun effectiveConcurrency(
        configured: Int,
        currentTier: MembershipTier,
        isLite: Boolean = BuildConfig.IS_LITE,
    ): Int {
        var resolved = 1
        for (option in options(isLite)) {
            if (option.count <= configured && isUnlocked(option, currentTier, isLite)) {
                resolved = option.count
            }
        }
        return resolved
    }

    /** 供无法走构造注入的遗留单例如 [ceui.lisa.core.Manager] 按实时会员权益读取有效并发上限。 */
    @JvmStatic
    fun effectiveConcurrency(context: Context?, configured: Int): Int {
        val tier = context?.planEntitlementsOrNull()?.currentTier() ?: MembershipTier.FREE
        return effectiveConcurrency(configured, tier, BuildConfig.IS_LITE)
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface DownloadConcurrencyEntitlementsEntryPoint {
    fun planEntitlements(): PlanEntitlements
}

private fun Context.planEntitlementsOrNull(): PlanEntitlements? = runCatching {
    EntryPointAccessors.fromApplication(
        applicationContext,
        DownloadConcurrencyEntitlementsEntryPoint::class.java,
    ).planEntitlements()
}.getOrNull()
