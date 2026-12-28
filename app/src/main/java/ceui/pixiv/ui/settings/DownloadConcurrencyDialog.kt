package ceui.pixiv.ui.settings

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.text.SpannableStringBuilder
import android.text.Spanned
import ceui.lisa.BuildConfig
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.core.Manager
import ceui.lisa.utils.Common
import ceui.lisa.utils.Local
import ceui.pixiv.download.DownloadConcurrencyOption
import ceui.pixiv.download.DownloadConcurrencyPolicy
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.recommend.TierBadgeSpan
import ceui.pixiv.ui.usage.MembershipTier
import ceui.pixiv.ui.usage.Nana7miUsageFragment
import ceui.pixiv.ui.usage.PlanEntitlements
import ceui.pixiv.witstudio.dialog.WitDialog

/**
 * 「同时下载数」单选弹窗与会员分档引导。
 *
 * 选项收敛为 1 / 2 / 3（免费）、8（PRO）、16（MAX）；Lite 渠道不售卖订阅，只展示 1 / 2 / 3。
 * 点击未解锁档位时拦截选中态切换，关闭选择器并弹出对应档位说明与订阅页跳转入口。
 */
object DownloadConcurrencyDialog {

    internal const val CHECKOUT_ENTRY: String = "download_concurrency"

    @JvmStatic
    @JvmOverloads
    fun formatSummary(
        context: Context,
        configured: Int,
        currentTier: MembershipTier,
        isLite: Boolean = BuildConfig.IS_LITE,
    ): CharSequence {
        val effective = DownloadConcurrencyPolicy.effectiveConcurrency(configured, currentTier, isLite)
        return formatBaseLabel(context, effective)
    }

    internal fun formatBaseLabel(context: Context, count: Int): String =
        if (count == 1) {
            context.getString(R.string.setting_max_concurrent_downloads_one)
        } else {
            context.getString(R.string.setting_max_concurrent_downloads_n, count)
        }

    internal fun formatOptionLabel(
        context: Context,
        option: DownloadConcurrencyOption,
        unlocked: Boolean,
    ): CharSequence {
        val baseText = formatBaseLabel(context, option.count)
        val badgeLabel = option.requiredTier.badgeLabel ?: return baseText
        val span = TierBadgeSpan.create(context, option.requiredTier, unlocked = unlocked)
            ?: return baseText
        return SpannableStringBuilder(baseText).apply {
            val start = length
            append(' ')
            append(badgeLabel)
            setSpan(span, start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    @JvmStatic
    fun show(
        context: Context,
        settingsProvider: SettingsProvider,
        entitlements: PlanEntitlements,
        onChanged: Runnable,
    ) {
        show(
            context = context,
            settingsProvider = settingsProvider,
            currentTier = entitlements.currentTier(),
            isLite = BuildConfig.IS_LITE,
            onChanged = onChanged,
        )
    }

    internal fun show(
        context: Context,
        settingsProvider: SettingsProvider,
        currentTier: MembershipTier,
        isLite: Boolean = BuildConfig.IS_LITE,
        onChanged: Runnable,
    ): WitDialog {
        val options = DownloadConcurrencyPolicy.options(isLite)
        val configured = settingsProvider.current()?.maxConcurrentDownloads ?: 1
        val effective = DownloadConcurrencyPolicy.effectiveConcurrency(configured, currentTier, isLite)
        val checkedIndex = options.indexOfFirst { it.count == effective }.coerceAtLeast(0)
        val labels = Array(options.size) { index ->
            val option = options[index]
            val unlocked = DownloadConcurrencyPolicy.isUnlocked(option, currentTier, isLite)
            formatOptionLabel(context, option, unlocked)
        }

        val builder = object : WitDialog.CheckableDialogBuilder(context) {
            override fun onItemClick(index: Int) {
                val option = options.getOrNull(index) ?: return
                if (!DownloadConcurrencyPolicy.isUnlocked(option, currentTier, isLite)) {
                    return
                }
                super.onItemClick(index)
            }
        }
        return builder
            .setCheckedIndex(checkedIndex)
            .addItems(labels) { dialog, which ->
                val option = options.getOrNull(which) ?: return@addItems
                if (!DownloadConcurrencyPolicy.isUnlocked(option, currentTier, isLite)) {
                    dialog.dismiss()
                    showUpgradePrompt(context, option, currentTier)
                    return@addItems
                }
                val chosen = option.count
                if (chosen != configured) {
                    // 点击时重读：弹窗开着时还原备份会整份换掉 Settings，拿旧实例保存会把它盖回去
                    settingsProvider.current()?.let { settings ->
                        settings.maxConcurrentDownloads = chosen
                        Local.setSettings(settings)
                    }
                }
                if (chosen != effective) {
                    onChanged.run()
                    Common.showToast(
                        context.getString(R.string.setting_max_concurrent_downloads_changed, chosen),
                    )
                    // 即时生效：仅 pump 新增的槽位，不要 startAll —— 那会把
                    // 用户手动暂停的 item 一并恢复，违反用户预期。
                    try {
                        Manager.get().pumpAvailableSlots()
                    } catch (_: Exception) {
                    }
                }
                dialog.dismiss()
            }
            .show()
    }

    internal fun buildSubscriptionIntent(context: Context, requiredTier: MembershipTier): Intent =
        Intent(context, TemplateActivity::class.java).apply {
            putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.NANA7MI_USAGE.key)
            putExtra(Nana7miUsageFragment.EXTRA_CHECKOUT_ENTRY, CHECKOUT_ENTRY)
            putExtra(Nana7miUsageFragment.EXTRA_FOCUS_TIER, requiredTier.planKey)
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

    internal fun showUpgradePrompt(
        context: Context,
        option: DownloadConcurrencyOption,
        currentTier: MembershipTier,
    ): WitDialog? {
        val tierLabel = option.requiredTier.badgeLabel ?: return null
        val messageRes = when {
            option.requiredTier == MembershipTier.PRO ->
                R.string.setting_max_concurrent_downloads_tier_msg_pro
            currentTier == MembershipTier.PRO ->
                R.string.setting_max_concurrent_downloads_tier_msg_max_from_pro
            else ->
                R.string.setting_max_concurrent_downloads_tier_msg_max
        }
        return WitDialog.MessageDialogBuilder(context)
            .setTitle(
                context.getString(
                    R.string.setting_max_concurrent_downloads_tier_title,
                    option.count,
                    tierLabel,
                ),
            )
            .setMessage(messageRes)
            .addAction(android.R.string.cancel) { dialog, _ -> dialog.dismiss() }
            .addAction(
                context.getString(R.string.setting_max_concurrent_downloads_tier_cta, tierLabel),
            ) { dialog, _ ->
                dialog.dismiss()
                context.startActivity(buildSubscriptionIntent(context, option.requiredTier))
            }
            .show()
    }
}
