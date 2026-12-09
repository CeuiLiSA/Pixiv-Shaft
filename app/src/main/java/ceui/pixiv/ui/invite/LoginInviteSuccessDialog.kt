package ceui.pixiv.ui.invite

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.pixiv.login.LoginInviteCelebration
import ceui.pixiv.login.LoginInviteRedemptionManager
import ceui.pixiv.login.invitePlanDisplayLabel
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.dialog.WitDialogView
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.iconTile
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.shape
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 在前台宿主（[MainActivity]）处于 `RESUMED` 态时接收登录邀请码兑换成功事件，
 * 使用 `witstudio` 的 [WitDialog] 弹窗展示受邀奖励详情，避免一条 Toast 一闪而过。
 */
object LoginInviteSuccessDialog {

    private const val TAG = "login-invite-redeem-success"

    @JvmStatic
    fun bind(activity: FragmentActivity, manager: LoginInviteRedemptionManager) {
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                manager.celebrations.collect { celebration ->
                    if (celebration == null) return@collect
                    if (SessionManager.loggedInUid != celebration.uid) {
                        manager.consumeCelebration(celebration.uid, celebration.code)
                        return@collect
                    }
                    if (activity.isFinishing || activity.isDestroyed) return@collect
                    val fm = activity.supportFragmentManager
                    if (fm.isStateSaved) return@collect
                    if (fm.findFragmentByTag(TAG) != null) {
                        manager.consumeCelebration(celebration.uid, celebration.code)
                        return@collect
                    }
                    if (!manager.consumeCelebration(celebration.uid, celebration.code)) {
                        return@collect
                    }
                    LoginInviteSuccessDialogFragment.newInstance(celebration).show(fm, TAG)
                }
            }
        }
    }
}

class LoginInviteSuccessDialogFragment : DialogFragment() {

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val args = arguments
        val code = args?.getString(ARG_CODE).orEmpty()
        val plan = args?.getString(ARG_PLAN).orEmpty().ifBlank { "pro" }
        val days = (args?.getInt(ARG_DAYS, 7) ?: 7).coerceAtLeast(1)
        val grantedUntil = args?.getLong(ARG_GRANTED_UNTIL, 0L) ?: 0L

        val builder = object : WitDialog.CustomDialogBuilder(requireContext()) {
            override fun onCreateContent(
                dialog: WitDialog,
                parent: WitDialogView,
                context: Context,
            ): View = wrapWithScroll(buildContentView(context, code, plan, days, grantedUntil))
        }
        builder.setTitle(R.string.login_invite_redeem_dialog_title)
        if (resources.configuration.fontScale >= 1.3f) {
            builder.setStackedMultilineActions()
        }
        builder.addAction(0, R.string.my_invite_title, WitDialogAction.ACTION_PROP_NEUTRAL) { d, _ ->
            d.dismiss()
            val ctx = activity ?: context ?: return@addAction
            ctx.startActivity(
                Intent(ctx, TemplateActivity::class.java).putExtra(
                    TemplateActivity.EXTRA_FRAGMENT,
                    TemplateRoute.LOGIN_INVITE.key,
                ),
            )
        }
        builder.addAction(
            0,
            R.string.login_invite_redeem_dialog_confirm,
            WitDialogAction.ACTION_PROP_POSITIVE,
        ) { d, _ ->
            d.dismiss()
        }
        return builder.create()
    }

    private fun buildContentView(
        context: Context,
        code: String,
        plan: String,
        days: Int,
        grantedUntil: Long,
    ): View {
        val palette = V3Palette.from(context)
        val text1 = context.color(ceui.pixiv.witstudio.R.color.wit_text_1)
        val text2 = context.color(ceui.pixiv.witstudio.R.color.wit_text_2)

        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(24), context.dp(12), context.dp(24), context.dp(16))
        }

        if (code.isNotBlank()) {
            column.addView(
                context.label(
                    context.getString(R.string.login_invite_redeem_dialog_subtitle, code),
                    size = 14f,
                    weight = 400,
                    color = text2,
                ).apply { lineHeightRatio(1.55f) },
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        val rewardCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = shape(
                radiusPx = context.dpF(20f),
                fill = palette.alpha10,
                stroke = palette.cardHairline,
                strokePx = context.hairlinePx(),
            )
            setPadding(context.dp(16), context.dp(16), context.dp(16), context.dp(16))
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(
            context.iconTile(R.drawable.ic_check_circle_black_24dp, size = 44),
            LinearLayout.LayoutParams(context.dp(44), context.dp(44)),
        )

        val summaryCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val rewardText = context.getString(
            R.string.login_invite_redeem_dialog_reward,
            days,
            invitePlanDisplayLabel(plan),
        )
        summaryCol.addView(
            context.label(rewardText, size = 18f, weight = 700, color = palette.textAccent).apply {
                fontFeatureSettings = "tnum"
                lineHeightRatio(1.3f)
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        headerRow.addView(
            summaryCol,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = context.dp(12)
            },
        )
        rewardCard.addView(
            headerRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        val formattedUntil = if (grantedUntil > 0L) {
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(grantedUntil))
        } else {
            ""
        }
        if (code.isNotBlank() || formattedUntil.isNotEmpty()) {
            rewardCard.addView(
                View(context).apply { setBackgroundColor(palette.cardHairline) },
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    context.hairlinePx(),
                ).apply {
                    topMargin = context.dp(12)
                    bottomMargin = context.dp(12)
                },
            )
        }
        var hasDetailRow = false
        if (code.isNotBlank()) {
            addDetailRow(
                parent = rewardCard,
                context = context,
                label = context.getString(R.string.login_invite_redeem_dialog_code_label),
                value = code,
                text1 = text1,
                text2 = text2,
                letterSpacing = 0.08f,
                topMarginDp = 0,
            )
            hasDetailRow = true
        }
        if (formattedUntil.isNotEmpty()) {
            addDetailRow(
                parent = rewardCard,
                context = context,
                label = context.getString(R.string.login_invite_redeem_dialog_expires),
                value = formattedUntil,
                text1 = text1,
                text2 = text2,
                letterSpacing = 0f,
                topMarginDp = if (hasDetailRow) 8 else 0,
            )
        }

        column.addView(
            rewardCard,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                if (code.isNotBlank()) topMargin = context.dp(14)
            },
        )

        column.addView(
            context.label(
                context.getString(R.string.login_invite_redeem_dialog_hint),
                size = 13f,
                weight = 400,
                color = text2,
            ).apply { lineHeightRatio(1.55f) },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(12) },
        )

        return column
    }

    private fun addDetailRow(
        parent: LinearLayout,
        context: Context,
        label: String,
        value: String,
        text1: Int,
        text2: Int,
        letterSpacing: Float,
        topMarginDp: Int,
    ) {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(
            context.label(label, size = 13f, weight = 400, color = text2),
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        row.addView(
            context.label(value, size = 13f, weight = 600, color = text1).apply {
                this.letterSpacing = letterSpacing
                fontFeatureSettings = "tnum"
                gravity = Gravity.END
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = context.dp(12)
            },
        )
        parent.addView(
            row,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                if (topMarginDp > 0) topMargin = context.dp(topMarginDp)
            },
        )
    }

    companion object {
        private const val ARG_CODE = "code"
        private const val ARG_PLAN = "plan"
        private const val ARG_DAYS = "days"
        private const val ARG_GRANTED_UNTIL = "granted_until"

        fun newInstance(celebration: LoginInviteCelebration): LoginInviteSuccessDialogFragment =
            LoginInviteSuccessDialogFragment().apply {
                arguments = bundleOf(
                    ARG_CODE to celebration.code,
                    ARG_PLAN to celebration.plan,
                    ARG_DAYS to celebration.days,
                    ARG_GRANTED_UNTIL to celebration.grantedUntil,
                )
            }
    }
}
